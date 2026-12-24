"""
Backup orchestrator.

Copies objects from the source bucket to the backup bucket and records what
was copied in a manifest. Four operations are supported, chosen by the event's
``backup_type``:

- full:         copy every object under ``source_prefix``
- incremental:  copy only objects that are new or changed since the previous
                incremental backup
- validation:   check that every object in the latest backups exists and is
                unchanged
- restore_test: read a few backed-up objects in full and verify their contents

Layout of the backup bucket:

    backups/<type>/<timestamp>/<source key>          copied objects
    backups/<type>/<timestamp>/manifest.json         record of that run
    backups/manifests/<type>/<source_prefix>latest.json
                                                     newest usable manifest

A manifest maps every source key to the backup copy that holds its current
contents, so one incremental manifest is enough to restore everything.
"""
import hashlib
import json
import logging
import os
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone

import boto3
from boto3.s3.transfer import TransferConfig
from botocore.config import Config
from botocore.exceptions import ClientError

logger = logging.getLogger()
logger.setLevel(logging.INFO)

WORKERS = 16
MIB = 1024 * 1024
# Larger objects are copied in parts; a single CopyObject call is limited to 5 GB.
MULTIPART_THRESHOLD_BYTES = 1024 * MIB
# Stop starting new copies when this little time is left, so that the manifest
# and the notification are still written before Lambda ends the run.
TIME_RESERVE_MS = 30_000
RESTORE_TEST_SAMPLE = 5
MAX_REPORTED_ERRORS = 10
MANIFEST_ROOT = 'backups/manifests/'
ARCHIVED_CLASSES = ('GLACIER', 'DEEP_ARCHIVE')

s3_client = boto3.client('s3', config=Config(
    max_pool_connections=WORKERS * 2,
    read_timeout=300,
    retries={'mode': 'standard', 'max_attempts': 5},
))
sns_client = boto3.client('sns')
cloudwatch_client = boto3.client('cloudwatch')


class BackupError(Exception):
    """Raised at the end of a failed run so that Lambda records an error."""


def lambda_handler(event, context):
    backup_type = event.get('backup_type', 'incremental')
    dry_run = event.get('dry_run', False)
    timestamp = datetime.now(timezone.utc).strftime('%Y%m%d_%H%M%S')
    start = datetime.now(timezone.utc)
    logger.info("Starting: type=%s, event=%s", backup_type, json.dumps(event))

    try:
        result = run_operation(event, backup_type, timestamp, dry_run, context)
    except Exception as e:
        logger.exception("Operation failed")
        result = {'success': False, 'errors': [str(e)]}

    result['duration_seconds'] = (datetime.now(timezone.utc) - start).total_seconds()

    if not dry_run:
        record_metrics(result, backup_type)
        send_notification(result, backup_type, timestamp)

    summary = json.dumps(result, default=str)
    if not result['success']:
        logger.error("Failed: %s", summary)
        raise BackupError(f"{backup_type} failed: {'; '.join(result['errors'])}")

    logger.info("Completed: %s", summary)
    return {
        'backup_type': backup_type,
        'timestamp': timestamp,
        'dry_run': dry_run,
        'result': result,
    }


def run_operation(event, backup_type, timestamp, dry_run, context):
    if backup_type in ('full', 'incremental'):
        return perform_backup(
            backup_type, event.get('source_prefix', 'data/'), timestamp, dry_run, context)
    if backup_type == 'validation':
        return perform_validation(event.get('source_prefix'), context)
    if backup_type == 'restore_test':
        return perform_restore_test(event.get('source_prefix'))
    raise ValueError(f"Unknown backup_type: {backup_type}")


# ---------------------------------------------------------------------------
# Backup
# ---------------------------------------------------------------------------

def perform_backup(backup_type, source_prefix, timestamp, dry_run, context):
    source_bucket = os.environ['SOURCE_BUCKET']
    backup_bucket = os.environ['BACKUP_BUCKET']
    backup_prefix = f"backups/{backup_type}/{timestamp}/"
    latest_key = f"{MANIFEST_ROOT}{backup_type}/{source_prefix}latest.json"

    source_objects = list_objects(source_bucket, source_prefix)

    # Start from the entries of the previous run that are still current.
    entries = {}
    if backup_type == 'incremental':
        previous = load_previous_entries(backup_bucket, latest_key)
        entries = {
            obj['Key']: previous[obj['Key']] for obj in source_objects
            if previous.get(obj['Key'], {}).get('source_etag') == obj['ETag']
        }
    to_copy = [obj for obj in source_objects if obj['Key'] not in entries]

    result = {
        'success': True,
        'errors': [],
        'source_prefix': source_prefix,
        'backup_prefix': backup_prefix,
        'objects_found': len(source_objects),
        'objects_unchanged': len(entries),
    }
    if dry_run:
        result['objects_to_back_up'] = len(to_copy)
        return result

    def copy(obj):
        return copy_object(source_bucket, backup_bucket, obj, backup_prefix + obj['Key'])

    copied, failures, not_started = run_parallel(copy, to_copy, context)
    entries.update((obj['Key'], entry) for obj, entry in copied)

    errors = [f"{obj['Key']}: {error}" for obj, error in failures]
    if not_started:
        errors.append(f"Ran out of time with {len(not_started)} objects left to copy")
    result.update({
        'success': not errors,
        'errors': errors[:MAX_REPORTED_ERRORS],
        'objects_backed_up': len(copied),
        'objects_failed': len(failures),
        'objects_not_started': len(not_started),
    })

    manifest = json.dumps({
        'backup_type': backup_type,
        'timestamp': timestamp,
        'source_bucket': source_bucket,
        'source_prefix': source_prefix,
        'complete': not errors,
        'objects': entries,
    }).encode()
    keys = [f"{backup_prefix}manifest.json"]
    # An unfinished incremental run still becomes "latest", so that the next run
    # carries on from it. An unfinished full run must not replace a finished one.
    if not errors or backup_type == 'incremental':
        keys.append(latest_key)
    for key in keys:
        s3_client.put_object(
            Bucket=backup_bucket, Key=key, Body=manifest, ContentType='application/json')
    return result


def load_previous_entries(bucket, key):
    """Entries of the previous manifest, or nothing if a fresh start is needed."""
    try:
        return load_manifest(bucket, key)['objects']
    except ClientError as e:
        code = e.response['Error']['Code']
        if code == 'NoSuchKey':
            logger.info("No previous incremental backup; copying everything")
            return {}
        if code == 'InvalidObjectState':
            logger.warning("Previous manifest is archived; copying everything")
            return {}
        raise


def copy_object(source_bucket, backup_bucket, obj, backup_key):
    """Copy one object and return its manifest entry."""
    source = {'Bucket': source_bucket, 'Key': obj['Key']}
    entry = {'backup_key': backup_key, 'size': obj['Size'], 'source_etag': obj['ETag']}

    if obj['Size'] < MULTIPART_THRESHOLD_BYTES:
        # Fails if the object changed after it was listed, so that the manifest
        # never describes contents that were not copied.
        response = s3_client.copy_object(
            CopySource=source, CopySourceIfMatch=obj['ETag'],
            Bucket=backup_bucket, Key=backup_key,
            MetadataDirective='COPY', TaggingDirective='COPY')
        entry['backup_etag'] = response['CopyObjectResult']['ETag']
        return entry

    # Multipart copies do not carry over metadata or tags, so set them here.
    head = s3_client.head_object(**source, IfMatch=obj['ETag'])
    tags = s3_client.get_object_tagging(**source)['TagSet']
    extra = {
        name: head[name] for name in
        ('ContentType', 'ContentEncoding', 'ContentDisposition', 'ContentLanguage',
         'CacheControl', 'Metadata') if head.get(name)
    }
    extra['CopySourceIfMatch'] = obj['ETag']
    s3_client.copy(
        source, backup_bucket, backup_key, ExtraArgs=extra,
        Config=TransferConfig(multipart_threshold=MULTIPART_THRESHOLD_BYTES,
                              multipart_chunksize=256 * MIB))
    if tags:
        s3_client.put_object_tagging(
            Bucket=backup_bucket, Key=backup_key, Tagging={'TagSet': tags})
    entry['backup_etag'] = s3_client.head_object(Bucket=backup_bucket, Key=backup_key)['ETag']
    return entry


# ---------------------------------------------------------------------------
# Validation and restore test
# ---------------------------------------------------------------------------

def perform_validation(source_prefix, context):
    """Check every object listed in the latest manifests."""
    bucket = os.environ['BACKUP_BUCKET']
    manifests = load_latest_manifests(bucket, source_prefix)
    errors = [
        f"Latest {m['backup_type']} backup of {m['source_prefix']} is incomplete"
        for m in manifests if not m['complete']
    ]
    # Several manifests can refer to the same backup copy; check it once.
    entries = {e['backup_key']: e for m in manifests for e in m['objects'].values()}

    def check(entry):
        head = s3_client.head_object(Bucket=bucket, Key=entry['backup_key'])
        if head['ContentLength'] != entry['size'] or head['ETag'] != entry['backup_etag']:
            raise ValueError("contents differ from the manifest")

    checked, failures, not_started = run_parallel(check, list(entries.values()), context)
    errors += [f"{entry['backup_key']}: {error}" for entry, error in failures]
    if not_started:
        errors.append(f"Ran out of time with {len(not_started)} objects left to check")
    return {
        'success': not errors,
        'errors': errors[:MAX_REPORTED_ERRORS],
        'manifests_checked': len(manifests),
        'objects_validated': len(checked),
        'objects_failed': len(failures),
    }


def perform_restore_test(source_prefix):
    """Read the smallest few backed-up objects in full and verify them."""
    bucket = os.environ['BACKUP_BUCKET']
    manifests = load_latest_manifests(bucket, source_prefix)
    entries = {e['backup_key']: e for m in manifests for e in m['objects'].values()}

    errors, restored, archived = [], 0, 0
    for entry in sorted(entries.values(), key=lambda e: e['size']):
        if restored + len(errors) >= RESTORE_TEST_SAMPLE:
            break
        try:
            head = s3_client.head_object(Bucket=bucket, Key=entry['backup_key'])
            if head.get('StorageClass') in ARCHIVED_CLASSES:
                archived += 1
                continue
            verify_contents(bucket, entry)
            restored += 1
        except Exception as e:
            errors.append(f"{entry['backup_key']}: {e}")

    if entries and not restored and not errors:
        errors.append("Every backed-up object is archived, so none could be read")
    return {
        'success': not errors,
        'errors': errors,
        'objects_restored': restored,
        'objects_skipped_archived': archived,
    }


def verify_contents(bucket, entry):
    digest, size = hashlib.md5(usedforsecurity=False), 0
    body = s3_client.get_object(Bucket=bucket, Key=entry['backup_key'])['Body']
    for chunk in body.iter_chunks(MIB):
        digest.update(chunk)
        size += len(chunk)
    if size != entry['size']:
        raise ValueError(f"expected {entry['size']} bytes, read {size}")
    etag = entry['backup_etag'].strip('"')
    # The ETag is the MD5 of the contents unless the copy was multipart ("-").
    if '-' not in etag and digest.hexdigest() != etag:
        raise ValueError("checksum does not match")


def load_latest_manifests(bucket, source_prefix):
    """Latest manifest of each backup type and prefix, optionally for one prefix."""
    manifests = [
        load_manifest(bucket, obj['Key']) for obj in list_objects(bucket, MANIFEST_ROOT)
    ]
    if source_prefix is not None:
        manifests = [m for m in manifests if m['source_prefix'] == source_prefix]
    if not manifests:
        raise ValueError("No backups found")
    return manifests


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

def load_manifest(bucket, key):
    return json.loads(s3_client.get_object(Bucket=bucket, Key=key)['Body'].read())


def list_objects(bucket, prefix):
    objects = []
    paginator = s3_client.get_paginator('list_objects_v2')
    for page in paginator.paginate(Bucket=bucket, Prefix=prefix):
        objects.extend(page.get('Contents', []))
    return objects


def run_parallel(function, items, context):
    """
    Call ``function`` on every item, starting no new calls when time runs short.

    Returns (item, value) pairs, (item, exception) pairs, and items not started.
    """
    done, failures, not_started = [], [], []

    def attempt(item):
        if context.get_remaining_time_in_millis() < TIME_RESERVE_MS:
            not_started.append(item)
            return
        try:
            done.append((item, function(item)))
        except Exception as e:
            logger.error("Failed on %s: %s", item.get('Key') or item.get('backup_key'), e)
            failures.append((item, e))

    with ThreadPoolExecutor(max_workers=WORKERS) as pool:
        for _ in pool.map(attempt, items):
            pass
    return done, failures, not_started


def record_metrics(result, backup_type):
    """
    Publish each metric twice: per backup type for the dashboard, and across all
    types for the alarms.
    """
    values = [
        ('BackupSuccess', 1 if result['success'] else 0, 'Count'),
        ('BackupFailure', 0 if result['success'] else 1, 'Count'),
        ('BackupDuration', result['duration_seconds'], 'Seconds'),
    ]
    if 'objects_backed_up' in result:
        values.append(('ObjectsBackedUp', result['objects_backed_up'], 'Count'))

    deployment = [
        {'Name': 'Project', 'Value': os.environ['PROJECT_NAME']},
        {'Name': 'Environment', 'Value': os.environ['ENVIRONMENT']},
    ]
    by_type = deployment + [{'Name': 'BackupType', 'Value': backup_type}]
    try:
        cloudwatch_client.put_metric_data(
            Namespace='BackupStrategy',
            MetricData=[
                {'MetricName': name, 'Value': value, 'Unit': unit, 'Dimensions': dimensions}
                for name, value, unit in values
                for dimensions in (deployment, by_type)
            ])
    except Exception as e:
        logger.error("Failed to record metrics: %s", e)


def send_notification(result, backup_type, timestamp):
    status = 'SUCCESS' if result['success'] else 'FAILED'
    message = {
        'backup_type': backup_type,
        'status': status,
        'timestamp': timestamp,
        'bucket': os.environ['BACKUP_BUCKET'],
        'details': result,
    }
    try:
        sns_client.publish(
            TopicArn=os.environ['SNS_TOPIC_ARN'],
            Subject=f"Backup {status}: {backup_type}"[:100],
            Message=json.dumps(message, indent=2, default=str))
    except Exception as e:
        logger.error("Failed to send notification: %s", e)
