"""Tests for the backup Lambda, run against a simulated S3 (moto)."""
import importlib.util
import json
import os
import pathlib
import unittest
from unittest import mock

os.environ.update({
    'AWS_DEFAULT_REGION': 'us-east-1',
    'AWS_ACCESS_KEY_ID': 'testing',
    'AWS_SECRET_ACCESS_KEY': 'testing',
    'SOURCE_BUCKET': 'source',
    'BACKUP_BUCKET': 'backup',
    'SNS_TOPIC_ARN': 'arn:aws:sns:us-east-1:123456789012:topic',
    'PROJECT_NAME': 'demo',
    'ENVIRONMENT': 'test',
})

import boto3
from moto import mock_aws

LAMBDA = (pathlib.Path(__file__).resolve().parents[2]
          / 'main/resources/lambda/backup-orchestrator/index.py')
INCREMENTAL_LATEST = 'backups/manifests/incremental/daily/latest.json'


class Context:
    """Lambda context that runs out of time after ``calls`` checks."""

    def __init__(self, calls=None):
        self.calls = calls

    def get_remaining_time_in_millis(self):
        if self.calls is None:
            return 900_000
        self.calls -= 1
        return 900_000 if self.calls >= 0 else 0


class BackupOrchestratorTest(unittest.TestCase):

    def setUp(self):
        aws = mock_aws()
        aws.start()
        self.addCleanup(aws.stop)
        self.s3 = boto3.client('s3')
        self.s3.create_bucket(Bucket='source')
        self.s3.create_bucket(Bucket='backup')

        spec = importlib.util.spec_from_file_location('index', LAMBDA)
        self.index = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.index)
        self.index.WORKERS = 1
        self.index.sns_client = self.sns = mock.Mock()
        self.index.cloudwatch_client = self.cloudwatch = mock.Mock()

        # Give every run its own timestamp, even within one second.
        self.run_number = 0

    def run_lambda(self, backup_type, context=None, **event):
        self.run_number += 1
        real = self.index.datetime
        clock = mock.Mock(wraps=real)
        clock.now.side_effect = lambda tz: real(2026, 1, self.run_number, tzinfo=tz)
        with mock.patch.object(self.index, 'datetime', clock):
            return self.index.lambda_handler(
                {'backup_type': backup_type, **event}, context or Context())['result']

    def put(self, key, body=b'data', **kwargs):
        self.s3.put_object(Bucket='source', Key=key, Body=body, **kwargs)

    def manifest(self, key=INCREMENTAL_LATEST):
        return json.loads(self.s3.get_object(Bucket='backup', Key=key)['Body'].read())

    def backed_up_body(self, source_key):
        key = self.manifest()['objects'][source_key]['backup_key']
        return self.s3.get_object(Bucket='backup', Key=key)['Body'].read()

    def test_full_copies_every_object(self):
        for i in range(1005):  # more than one page of list results
            self.put(f'weekly/{i}')
        result = self.run_lambda('full', source_prefix='weekly/')
        self.assertEqual(result['objects_backed_up'], 1005)

    def test_full_copies_unchanged_objects_again(self):
        self.put('weekly/a')
        self.run_lambda('full', source_prefix='weekly/')
        result = self.run_lambda('full', source_prefix='weekly/')
        self.assertEqual(result['objects_backed_up'], 1)

    def test_incremental_copies_only_new_and_changed_objects(self):
        for name in ('same', 'changed', 'deleted'):
            self.put(f'daily/{name}', b'old')
        self.run_lambda('incremental', source_prefix='daily/')

        self.put('daily/changed', b'new')
        self.put('daily/added')
        self.s3.delete_object(Bucket='source', Key='daily/deleted')
        result = self.run_lambda('incremental', source_prefix='daily/')

        self.assertEqual(result['objects_backed_up'], 2)
        self.assertEqual(result['objects_unchanged'], 1)
        self.assertEqual(set(self.manifest()['objects']),
                         {'daily/same', 'daily/changed', 'daily/added'})
        self.assertEqual(self.backed_up_body('daily/same'), b'old')
        self.assertEqual(self.backed_up_body('daily/changed'), b'new')

    def test_metadata_and_tags_are_kept(self):
        for threshold in (self.index.MULTIPART_THRESHOLD_BYTES, 1):
            with self.subTest(threshold=threshold):
                self.index.MULTIPART_THRESHOLD_BYTES = threshold
                self.put('daily/a', str(threshold).encode(), ContentType='text/csv',
                         Metadata={'owner': 'me'}, Tagging='team=a%2Bb')
                self.run_lambda('incremental', source_prefix='daily/')
                key = self.manifest()['objects']['daily/a']['backup_key']
                head = self.s3.head_object(Bucket='backup', Key=key)
                tags = self.s3.get_object_tagging(Bucket='backup', Key=key)['TagSet']
                self.assertEqual(head['ContentType'], 'text/csv')
                self.assertEqual(head['Metadata'], {'owner': 'me'})
                self.assertEqual(tags, [{'Key': 'team', 'Value': 'a+b'}])
                self.run_lambda('validation')

    def test_run_out_of_time_fails_and_next_incremental_continues(self):
        for i in range(5):
            self.put(f'daily/{i}')
        with self.assertRaisesRegex(self.index.BackupError, '3 objects left'):
            self.run_lambda('incremental', Context(calls=2), source_prefix='daily/')
        result = self.run_lambda('incremental', source_prefix='daily/')
        self.assertEqual(result['objects_backed_up'], 3)
        self.assertEqual(len(self.manifest()['objects']), 5)

    def test_unfinished_full_backup_does_not_replace_latest(self):
        latest = 'backups/manifests/full/weekly/latest.json'
        self.put('weekly/a')
        self.put('weekly/b')
        self.run_lambda('full', source_prefix='weekly/')
        before = self.manifest(latest)
        with self.assertRaises(self.index.BackupError):
            self.run_lambda('full', Context(calls=1), source_prefix='weekly/')
        self.assertEqual(self.manifest(latest), before)

    def test_one_failed_object_does_not_stop_the_others(self):
        self.put('daily/bad')
        self.put('daily/good')
        real = self.index.copy_object

        def copy(source, backup, obj, key):
            if obj['Key'] == 'daily/bad':
                raise RuntimeError('boom')
            return real(source, backup, obj, key)

        with mock.patch.object(self.index, 'copy_object', copy):
            with self.assertRaisesRegex(self.index.BackupError, 'daily/bad: boom'):
                self.run_lambda('incremental', source_prefix='daily/')
        self.assertEqual(set(self.manifest()['objects']), {'daily/good'})

    def test_empty_source_succeeds(self):
        self.assertEqual(
            self.run_lambda('incremental', source_prefix='daily/')['objects_backed_up'], 0)

    def test_dry_run_changes_and_reports_nothing(self):
        self.put('daily/a')
        result = self.run_lambda('incremental', source_prefix='daily/', dry_run=True)
        self.assertEqual(result['objects_to_back_up'], 1)
        self.assertNotIn('Contents', self.s3.list_objects_v2(Bucket='backup'))
        self.cloudwatch.put_metric_data.assert_not_called()
        self.sns.publish.assert_not_called()

    def test_validation_and_restore_test_detect_damage(self):
        self.put('daily/a', b'good')
        self.put('daily/b', b'good')
        self.run_lambda('incremental', source_prefix='daily/')
        self.assertEqual(self.run_lambda('validation')['objects_validated'], 2)
        self.assertEqual(self.run_lambda('restore_test')['objects_restored'], 2)

        key = self.manifest()['objects']['daily/a']['backup_key']
        self.s3.put_object(Bucket='backup', Key=key, Body=b'evil')
        for operation in ('validation', 'restore_test'):
            with self.assertRaisesRegex(self.index.BackupError, 'daily/a'):
                self.run_lambda(operation)

        self.s3.delete_object(Bucket='backup', Key=key)
        for operation in ('validation', 'restore_test'):
            with self.assertRaisesRegex(self.index.BackupError, 'daily/a'):
                self.run_lambda(operation)

    def test_validation_without_backups_fails(self):
        with self.assertRaisesRegex(self.index.BackupError, 'No backups found'):
            self.run_lambda('validation')

    def test_failure_is_reported(self):
        with self.assertRaisesRegex(self.index.BackupError, 'Unknown backup_type'):
            self.run_lambda('typo')
        self.assertIn('FAILED', self.sns.publish.call_args.kwargs['Subject'])
        metrics = self.cloudwatch.put_metric_data.call_args.kwargs['MetricData']
        failures = [m for m in metrics if m['MetricName'] == 'BackupFailure']
        self.assertEqual([m['Value'] for m in failures], [1, 1])
        self.assertEqual([[d['Name'] for d in m['Dimensions']] for m in failures],
                         [['Project', 'Environment'], ['Project', 'Environment', 'BackupType']])


if __name__ == '__main__':
    unittest.main()
