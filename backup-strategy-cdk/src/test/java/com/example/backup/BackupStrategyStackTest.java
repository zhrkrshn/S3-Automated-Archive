package com.example.backup;

import org.junit.jupiter.api.Test;
import software.amazon.awscdk.App;
import software.amazon.awscdk.Environment;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.assertions.Match;
import software.amazon.awscdk.assertions.Template;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackupStrategyStackTest {

    private static final String DR_BUCKET = "backup-strategy-dr-dev-us-west-2-123456789012";

    private final BackupStrategyStack.Config config = new BackupStrategyStack.Config();

    private static StackProps props(String region) {
        return StackProps.builder()
                .env(Environment.builder().account("123456789012").region(region).build())
                .build();
    }

    private Template backupTemplate() {
        return Template.fromStack(new BackupStrategyStack(new App(), "Backup", props("us-east-1"), config));
    }

    @Test
    void lambdaUsesSeparateBucketsAndTheMonitoredLogGroup() {
        backupTemplate().hasResourceProperties("AWS::Lambda::Function", Map.of(
                "FunctionName", "backup-strategy-backup-orchestrator-dev",
                "LoggingConfig", Map.of("LogGroup", Map.of("Ref", Match.stringLikeRegexp("BackupLogGroup"))),
                "Environment", Map.of("Variables", Match.objectLike(Map.of(
                        "SOURCE_BUCKET", Map.of("Ref", Match.stringLikeRegexp("SourceBucket")),
                        "BACKUP_BUCKET", Map.of("Ref", Match.stringLikeRegexp("BackupBucket")))))));
    }

    @Test
    void failureAlarmWatchesTheMetricTheLambdaPublishes() {
        backupTemplate().hasResourceProperties("AWS::CloudWatch::Alarm", Map.of(
                "MetricName", "BackupFailure",
                "TreatMissingData", "notBreaching",
                "Dimensions", Match.arrayWith(List.of(
                        Map.of("Name", "Environment", "Value", "dev"),
                        Map.of("Name", "Project", "Value", "backup-strategy")))));
    }

    @Test
    void cloudWatchMayUseTheNotificationKey() {
        backupTemplate().hasResourceProperties("AWS::KMS::Key", Map.of(
                "KeyPolicy", Match.objectLike(Map.of("Statement", Match.arrayWith(List.of(
                        Match.objectLike(Map.of(
                                "Action", List.of("kms:Decrypt", "kms:GenerateDataKey*"),
                                "Principal", Map.of("Service", "cloudwatch.amazonaws.com")))))))));
    }

    @Test
    void backupsReplicateToTheBucketInTheDrRegion() {
        Template drTemplate = Template.fromStack(
                new DisasterRecoveryStack(new App(), "DR", props("us-west-2"), config));
        drTemplate.hasResourceProperties("AWS::S3::Bucket", Map.of(
                "BucketName", DR_BUCKET,
                "VersioningConfiguration", Map.of("Status", "Enabled")));

        Template template = backupTemplate();
        template.hasResourceProperties("AWS::S3::Bucket", Map.of(
                "ReplicationConfiguration", Match.objectLike(Map.of("Rules", List.of(
                        Match.objectLike(Map.of("Destination", Match.objectLike(Map.of(
                                "Bucket", Map.of("Fn::Join", List.of("", List.of(
                                        "arn:", Map.of("Ref", "AWS::Partition"), ":s3:::" + DR_BUCKET))))))))))));
        template.hasResourceProperties("AWS::IAM::Policy", Map.of(
                "PolicyDocument", Match.objectLike(Map.of("Statement", Match.arrayWith(List.of(
                        Match.objectLike(Map.of("Action",
                                List.of("s3:GetReplicationConfiguration", "s3:ListBucket")))))))));
    }

    @Test
    void replicationCanBeTurnedOff() {
        config.enableCrossRegionReplication = false;
        backupTemplate().hasResourceProperties("AWS::S3::Bucket", Map.of(
                "ReplicationConfiguration", Match.absent(),
                "LifecycleConfiguration", Match.anyValue()));
        assertTrue(backupTemplate().findResources("AWS::S3::Bucket", Map.of("Properties",
                Map.of("ReplicationConfiguration", Match.anyValue()))).isEmpty());
    }

    @Test
    void invalidSettingsAreRejected() {
        config.disasterRecoveryRegion = "us-east-1";
        assertThrows(RuntimeException.class, this::backupTemplate);

        config.disasterRecoveryRegion = "us-west-2";
        config.transitionToIADays = 29;
        assertThrows(IllegalArgumentException.class, this::backupTemplate);

        config.transitionToIADays = 30;
        config.projectName = "a-project-name-that-is-far-too-long-for-a-bucket";
        assertThrows(IllegalArgumentException.class, this::backupTemplate);
    }
}
