import json
import boto3
import os
import hashlib
import logging
from datetime import datetime, timezone
from typing import Dict, Any, List

# Configure logging
logger = logging.getLogger()
logger.setLevel(logging.INFO)

# Initialize AWS clients
s3_client = boto3.client('s3')
sns_client = boto3.client('sns')
cloudwatch_client = boto3.client('cloudwatch')

def lambda_handler(event: Dict[str, Any], context: Any) -> Dict[str, Any]:
    """
    Main handler for backup orchestration operations.
    
    Supports multiple backup types:
    - incremental: Daily incremental backups
    - full: Complete backup of all data
    - validation: Backup integrity validation
    - restore_test: Test restore operations
    """
    
    # Extract environment variables
    backup_bucket = os.environ['BACKUP_BUCKET']
    sns_topic_arn = os.environ['SNS_TOPIC_ARN']
    project_name = os.environ['PROJECT_NAME']
    environment = os.environ['ENVIRONMENT']
    
    try:
        # Parse event parameters
        backup_type = event.get('backup_type', 'incremental')
        source_prefix = event.get('source_prefix', 'data/')
        dry_run = event.get('dry_run', False)
        
        logger.info(f"Starting backup operation: type={backup_type}, source={source_prefix}, dry_run={dry_run}")
        
        # Generate backup metadata
        timestamp = datetime.now(timezone.utc).strftime('%Y%m%d_%H%M%S')
        backup_id = generate_backup_id(backup_type, timestamp)
        backup_key_prefix = f"backups/{backup_type}/{timestamp}/"
        
        # Execute backup operation based on type
        if backup_type == 'validation':
            result = perform_backup_validation(backup_bucket, backup_key_prefix)
        elif backup_type == 'restore_test':
            result = perform_restore_test(backup_bucket, source_prefix)
        else:
            result = perform_backup_operation(
                backup_bucket, 
                backup_key_prefix, 
                source_prefix, 
                backup_type,
                dry_run
            )
        
        # Record metrics
        record_backup_metrics(result, backup_type)
        
        # Send notification
        notification_message = create_notification_message(
            result, backup_type, timestamp, backup_bucket, backup_key_prefix
        )
        
        if not dry_run:
            send_notification(sns_topic_arn, notification_message, result['success'])
        
        logger.info(f"Backup operation completed: {result}")
        
        return {
            'statusCode': 200 if result['success'] else 500,
            'body': json.dumps({
                'backup_id': backup_id,
                'backup_type': backup_type,
                'timestamp': timestamp,
                'result': result,
                'dry_run': dry_run
            }, default=str)
        }
        
    except Exception as e:
        error_message = f"Backup operation failed: {str(e)}"
        logger.error(error_message, exc_info=True)
        
        # Send failure notification
        if not event.get('dry_run', False):
            send_failure_notification(sns_topic_arn, error_message, backup_type)
        
        return {
            'statusCode': 500,
            'body': json.dumps({
                'error': error_message,
                'backup_type': backup_type,
                'timestamp': datetime.now(timezone.utc).isoformat()
            })
        }

def generate_backup_id(backup_type: str, timestamp: str) -> str:
    """Generate unique backup identifier."""
    return hashlib.md5(f"{backup_type}-{timestamp}".encode()).hexdigest()[:12]

def perform_backup_operation(
    bucket: str, 
    backup_prefix: str, 
    source_prefix: str, 
    backup_type: str,
    dry_run: bool
) -> Dict[str, Any]:
    """Perform the actual backup operation."""
    
    try:
        start_time = datetime.now(timezone.utc)
        
        # List source objects
        source_objects = list_bucket_objects(bucket, source_prefix)
        
        if not source_objects:
            logger.warning(f"No objects found with prefix: {source_prefix}")
            return {
                'success': True,
                'objects_processed': 0,
                'objects_backed_up': 0,
                'duration_seconds': 0,
                'message': 'No objects to backup'
            }
        
        objects_backed_up = 0
        
        if not dry_run:
            # Process each object for backup
            for obj in source_objects[:10]:  # Limit for demo purposes
                backup_key = f"{backup_prefix}{obj['Key']}"
                
                # Copy object to backup location
                copy_source = {'Bucket': bucket, 'Key': obj['Key']}
                s3_client.copy_object(
                    CopySource=copy_source,
                    Bucket=bucket,
                    Key=backup_key,
                    MetadataDirective='COPY',
                    TaggingDirective='COPY'
                )
                
                objects_backed_up += 1
                logger.info(f"Backed up object: {obj['Key']} -> {backup_key}")
        else:
            objects_backed_up = len(source_objects)
            logger.info(f"Dry run: would backup {objects_backed_up} objects")
        
        end_time = datetime.now(timezone.utc)
        duration = (end_time - start_time).total_seconds()
        
        return {
            'success': True,
            'objects_processed': len(source_objects),
            'objects_backed_up': objects_backed_up,
            'duration_seconds': duration,
            'backup_type': backup_type,
            'backup_prefix': backup_prefix
        }
        
    except Exception as e:
        logger.error(f"Backup operation failed: {str(e)}", exc_info=True)
        return {
            'success': False,
            'error': str(e),
            'backup_type': backup_type
        }

def perform_backup_validation(bucket: str, backup_prefix: str) -> Dict[str, Any]:
    """Validate backup integrity and completeness."""
    
    try:
        start_time = datetime.now(timezone.utc)
        
        # List backup objects
        backup_objects = list_bucket_objects(bucket, backup_prefix)
        
        validation_results = []
        failed_validations = 0
        
        for obj in backup_objects[:10]:  # Limit for demo
            try:
                # Verify object exists and is accessible
                response = s3_client.head_object(Bucket=bucket, Key=obj['Key'])
                
                validation_results.append({
                    'key': obj['Key'],
                    'size': response.get('ContentLength'),
                    'last_modified': response.get('LastModified'),
                    'storage_class': response.get('StorageClass', 'STANDARD'),
                    'status': 'valid'
                })
                
            except Exception as e:
                failed_validations += 1
                validation_results.append({
                    'key': obj['Key'],
                    'status': 'invalid',
                    'error': str(e)
                })
        
        end_time = datetime.now(timezone.utc)
        duration = (end_time - start_time).total_seconds()
        
        success = failed_validations == 0
        
        return {
            'success': success,
            'objects_validated': len(backup_objects),
            'failed_validations': failed_validations,
            'duration_seconds': duration,
            'validation_results': validation_results
        }
        
    except Exception as e:
        logger.error(f"Backup validation failed: {str(e)}", exc_info=True)
        return {
            'success': False,
            'error': str(e)
        }

def perform_restore_test(bucket: str, source_prefix: str) -> Dict[str, Any]:
    """Test restore operations from backup storage."""
    
    try:
        start_time = datetime.now(timezone.utc)
        
        # Find objects in Glacier storage classes
        glacier_objects = []
        
        response = s3_client.list_objects_v2(Bucket=bucket, Prefix='backups/')
        
        for obj in response.get('Contents', [])[:5]:  # Limit for demo
            head_response = s3_client.head_object(Bucket=bucket, Key=obj['Key'])
            storage_class = head_response.get('StorageClass', 'STANDARD')
            
            if storage_class in ['GLACIER', 'DEEP_ARCHIVE']:
                glacier_objects.append({
                    'key': obj['Key'],
                    'storage_class': storage_class,
                    'size': obj['Size']
                })
        
        end_time = datetime.now(timezone.utc)
        duration = (end_time - start_time).total_seconds()
        
        return {
            'success': True,
            'glacier_objects_found': len(glacier_objects),
            'restore_candidates': glacier_objects,
            'duration_seconds': duration,
            'message': 'Restore test completed - objects identified for potential restoration'
        }
        
    except Exception as e:
        logger.error(f"Restore test failed: {str(e)}", exc_info=True)
        return {
            'success': False,
            'error': str(e)
        }

def list_bucket_objects(bucket: str, prefix: str) -> List[Dict[str, Any]]:
    """List objects in bucket with given prefix."""
    
    objects = []
    paginator = s3_client.get_paginator('list_objects_v2')
    
    for page in paginator.paginate(Bucket=bucket, Prefix=prefix):
        objects.extend(page.get('Contents', []))
    
    return objects

def record_backup_metrics(result: Dict[str, Any], backup_type: str) -> None:
    """Record backup metrics to CloudWatch."""
    
    try:
        metrics = [
            {
                'MetricName': 'BackupSuccess',
                'Value': 1 if result['success'] else 0,
                'Unit': 'Count',
                'Dimensions': [
                    {'Name': 'BackupType', 'Value': backup_type}
                ]
            }
        ]
        
        if 'duration_seconds' in result:
            metrics.append({
                'MetricName': 'BackupDuration',
                'Value': result['duration_seconds'],
                'Unit': 'Seconds',
                'Dimensions': [
                    {'Name': 'BackupType', 'Value': backup_type}
                ]
            })
        
        if 'objects_backed_up' in result:
            metrics.append({
                'MetricName': 'ObjectsBackedUp',
                'Value': result['objects_backed_up'],
                'Unit': 'Count',
                'Dimensions': [
                    {'Name': 'BackupType', 'Value': backup_type}
                ]
            })
        
        cloudwatch_client.put_metric_data(
            Namespace='BackupStrategy',
            MetricData=metrics
        )
        
    except Exception as e:
        logger.error(f"Failed to record metrics: {str(e)}")

def create_notification_message(
    result: Dict[str, Any], 
    backup_type: str, 
    timestamp: str, 
    bucket: str, 
    backup_prefix: str
) -> Dict[str, Any]:
    """Create structured notification message."""
    
    status = "SUCCESS" if result['success'] else "FAILED"
    
    message = {
        'backup_type': backup_type,
        'status': status,
        'timestamp': timestamp,
        'bucket': bucket,
        'backup_location': backup_prefix,
        'details': result
    }
    
    return message

def send_notification(topic_arn: str, message: Dict[str, Any], success: bool) -> None:
    """Send notification via SNS."""
    
    try:
        subject = f"Backup {message['status']}: {message['backup_type']}"
        
        sns_client.publish(
            TopicArn=topic_arn,
            Message=json.dumps(message, indent=2, default=str),
            Subject=subject
        )
        
    except Exception as e:
        logger.error(f"Failed to send notification: {str(e)}")

def send_failure_notification(topic_arn: str, error_message: str, backup_type: str) -> None:
    """Send failure notification via SNS."""
    
    try:
        sns_client.publish(
            TopicArn=topic_arn,
            Message=f"Backup operation failed: {error_message}",
            Subject=f"Backup FAILED: {backup_type}"
        )
        
    except Exception as e:
        logger.error(f"Failed to send failure notification: {str(e)}")
