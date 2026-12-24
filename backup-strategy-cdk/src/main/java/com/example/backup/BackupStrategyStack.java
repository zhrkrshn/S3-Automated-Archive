package com.example.backup;

import software.amazon.awscdk.CfnOutput;
import software.amazon.awscdk.CustomResource;
import software.amazon.awscdk.Duration;
import software.amazon.awscdk.RemovalPolicy;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.Tags;
import software.amazon.awscdk.customresources.Provider;
import software.amazon.awscdk.services.cloudwatch.Alarm;
import software.amazon.awscdk.services.cloudwatch.ComparisonOperator;
import software.amazon.awscdk.services.cloudwatch.Dashboard;
import software.amazon.awscdk.services.cloudwatch.GraphWidget;
import software.amazon.awscdk.services.cloudwatch.IMetric;
import software.amazon.awscdk.services.cloudwatch.LogQueryVisualizationType;
import software.amazon.awscdk.services.cloudwatch.LogQueryWidget;
import software.amazon.awscdk.services.cloudwatch.Metric;
import software.amazon.awscdk.services.cloudwatch.MetricOptions;
import software.amazon.awscdk.services.cloudwatch.TreatMissingData;
import software.amazon.awscdk.services.cloudwatch.actions.SnsAction;
import software.amazon.awscdk.services.events.Rule;
import software.amazon.awscdk.services.events.RuleTargetInput;
import software.amazon.awscdk.services.events.Schedule;
import software.amazon.awscdk.services.events.targets.LambdaFunction;
import software.amazon.awscdk.services.events.targets.LambdaFunctionProps;
import software.amazon.awscdk.services.iam.Effect;
import software.amazon.awscdk.services.iam.IPrincipal;
import software.amazon.awscdk.services.iam.ManagedPolicy;
import software.amazon.awscdk.services.iam.PolicyStatement;
import software.amazon.awscdk.services.iam.Role;
import software.amazon.awscdk.services.iam.ServicePrincipal;
import software.amazon.awscdk.services.kms.Alias;
import software.amazon.awscdk.services.kms.Key;
import software.amazon.awscdk.services.lambda.Code;
import software.amazon.awscdk.services.lambda.Function;
import software.amazon.awscdk.services.lambda.Runtime;
import software.amazon.awscdk.services.logs.LogGroup;
import software.amazon.awscdk.services.logs.RetentionDays;
import software.amazon.awscdk.services.s3.BlockPublicAccess;
import software.amazon.awscdk.services.s3.Bucket;
import software.amazon.awscdk.services.s3.BucketEncryption;
import software.amazon.awscdk.services.s3.CfnBucket;
import software.amazon.awscdk.services.s3.IBucket;
import software.amazon.awscdk.services.s3.IntelligentTieringConfiguration;
import software.amazon.awscdk.services.s3.LifecycleRule;
import software.amazon.awscdk.services.s3.NoncurrentVersionTransition;
import software.amazon.awscdk.services.s3.StorageClass;
import software.amazon.awscdk.services.s3.Transition;
import software.amazon.awscdk.services.sns.Topic;
import software.amazon.awscdk.services.sns.subscriptions.EmailSubscription;
import software.constructs.Construct;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CDK translation of the "Comprehensive backup strategy" CloudFormation template.
 *
 * <p>Implements: a source bucket for the files to back up, a separate
 * encrypted &amp; versioned S3 backup bucket with a
 * Standard -&gt; IA -&gt; Glacier -&gt; Deep Archive lifecycle (plus optional
 * Intelligent-Tiering), a separate access-log bucket, a KMS-encrypted
 * CloudWatch log group, an SNS notification topic (with optional email
 * subscription), a Lambda-based backup orchestrator invoked on daily/weekly
 * EventBridge schedules, a set of CloudWatch alarms, a monitoring dashboard,
 * and optional replication to a bucket in another region
 * ({@link DisasterRecoveryStack}).
 *
 * <p>Design notes on the CloudFormation -&gt; CDK translation:
 * <ul>
 *   <li>CloudFormation {@code Parameters} become typed fields on {@link Config},
 *       supplied to the stack constructor (the idiomatic CDK equivalent -
 *       resolved at synthesis time instead of deploy time). {@link #validate}
 *       enforces the same allowed-value / min / max constraints the template
 *       declared via {@code AllowedValues}/{@code AllowedPattern}/{@code MinValue}/{@code MaxValue}.</li>
 *   <li>CloudFormation {@code Conditions} become plain Java {@code if} statements,
 *       since {@link Config} values are known when the app synthesizes.</li>
 *   <li>The {@code RandomId} custom resource is reimplemented against the CDK
 *       {@code Provider} framework instead of the hand-rolled {@code cfnresponse}
 *       signaling the original inline Lambda used (that trick only works for
 *       literal {@code ZipFile} code embedded directly in a CloudFormation
 *       template, not for CDK-packaged assets).</li>
 *   <li>The {@code IntelligentTieringConfig} and {@code BackupBucketReplication}
 *       resources in the original template both re-declare
 *       {@code AWS::S3::Bucket} with the *same* {@code BucketName} as
 *       {@code BackupBucket} purely to bolt extra properties onto it - two
 *       resources cannot really own one physical bucket in CloudFormation.
 *       Here those properties are attached directly to the one
 *       {@code BackupBucket} construct instead (via the L2 prop for
 *       Intelligent-Tiering, and via an L1 property override for
 *       replication), which is both more correct and more idiomatic CDK.</li>
 * </ul>
 */
public class BackupStrategyStack extends Stack {

    /** Typed equivalent of the template's {@code Parameters} block. */
    public static class Config {
        public String projectName = "backup-strategy";
        public String environment = "dev";
        public String notificationEmail = "";

        public boolean enableIntelligentTiering = true;
        public int retainObjectsAfterDeletionDays = 2555;

        public int transitionToIADays = 30;
        public int transitionToGlacierDays = 90;
        public int transitionToDeepArchiveDays = 365;

        public int lambdaTimeoutSeconds = 900;
        public int lambdaMemorySizeMb = 256;

        public String dailyBackupSchedule = "cron(0 2 * * ? *)";
        public String weeklyBackupSchedule = "cron(0 1 ? * SUN *)";

        public boolean enableCrossRegionReplication = true;
        public String disasterRecoveryRegion = "us-west-2";

        void validate() {
            if (!projectName.matches("^[a-z0-9-]+$")) {
                throw new IllegalArgumentException(
                        "projectName must contain only lowercase letters, numbers, and hyphens");
            }
            List<String> allowedEnvs = List.of("dev", "test", "staging", "prod");
            if (!allowedEnvs.contains(environment)) {
                throw new IllegalArgumentException("environment must be one of " + allowedEnvs);
            }
            if (!notificationEmail.isEmpty()
                    && !notificationEmail.matches("^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}$")) {
                throw new IllegalArgumentException("notificationEmail must be a valid email address or empty");
            }
            requireRange("retainObjectsAfterDeletionDays", retainObjectsAfterDeletionDays, 365, 10000);
            requireRange("transitionToIADays", transitionToIADays, 30, 365);
            requireRange("transitionToGlacierDays", transitionToGlacierDays, 30, 730);
            requireRange("transitionToDeepArchiveDays", transitionToDeepArchiveDays, 90, 3650);
            requireRange("lambdaTimeoutSeconds", lambdaTimeoutSeconds, 60, 900);
            requireRange("lambdaMemorySizeMb", lambdaMemorySizeMb, 128, 3008);
            List<String> allowedRegions = List.of("us-east-1", "us-east-2", "us-west-1", "us-west-2",
                    "eu-west-1", "eu-central-1", "ap-southeast-1", "ap-northeast-1");
            if (!allowedRegions.contains(disasterRecoveryRegion)) {
                throw new IllegalArgumentException("disasterRecoveryRegion must be one of " + allowedRegions);
            }
            // S3 limits bucket names to 63 characters; account IDs have 12 digits.
            int drNameLength = DisasterRecoveryStack.bucketName(this, "123456789012").length();
            if (enableCrossRegionReplication && drNameLength > 63) {
                throw new IllegalArgumentException("projectName is too long for the DR bucket name; shorten it by "
                        + (drNameLength - 63) + " characters");
            }
        }

        private static void requireRange(String name, int value, int min, int max) {
            if (value < min || value > max) {
                throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
            }
        }
    }

    public BackupStrategyStack(final Construct scope, final String id, final StackProps props, final Config cfg) {
        super(scope, id, props);
        cfg.validate();

        String projectName = cfg.projectName;
        String environment = cfg.environment;

        // Tags cascade to every taggable resource in the stack, mirroring the
        // Project/Environment tag pair the original template attached to
        // almost every resource individually.
        Tags.of(this).add("Project", projectName);
        Tags.of(this).add("Environment", environment);

        // ------------------------------------------------------------------
        // Random ID generator (custom resource), used to make bucket names
        // globally unique the same way RandomId/RandomIdFunction did.
        // ------------------------------------------------------------------
        Function randomIdHandler = Function.Builder.create(this, "RandomIdFunction")
                .functionName(projectName + "-random-id-generator-" + environment)
                .runtime(Runtime.PYTHON_3_13)
                .handler("index.handler")
                .code(Code.fromAsset("src/main/resources/lambda/random-id"))
                .timeout(Duration.seconds(60))
                .build();

        Provider randomIdProvider = Provider.Builder.create(this, "RandomIdProvider")
                .onEventHandler(randomIdHandler)
                .build();

        CustomResource randomId = CustomResource.Builder.create(this, "RandomId")
                .serviceToken(randomIdProvider.getServiceToken())
                .properties(map("Length", 8))
                .build();

        String randomIdSuffix = randomId.getAttString("RandomId");

        // ------------------------------------------------------------------
        // KMS key + alias for CloudWatch Logs encryption
        // ------------------------------------------------------------------
        Key backupLogGroupKmsKey = Key.Builder.create(this, "BackupLogGroupKMSKey")
                .description("KMS key for backup strategy CloudWatch logs encryption")
                .removalPolicy(RemovalPolicy.RETAIN)
                .build();

        String logGroupName = "/aws/backup-strategy/" + projectName + "-" + environment;

        Map<String, Object> logsEncryptionContextCondition = map("ArnEquals", map(
                "kms:EncryptionContext:aws:logs:arn",
                "arn:aws:logs:" + this.getRegion() + ":" + this.getAccount() + ":log-group:" + logGroupName));

        backupLogGroupKmsKey.addToResourcePolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .principals(List.<IPrincipal>of(new ServicePrincipal("logs." + this.getRegion() + ".amazonaws.com")))
                .actions(List.of("kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:DescribeKey"))
                .resources(List.of("*"))
                .conditions(logsEncryptionContextCondition)
                .build());

        Alias backupLogGroupKmsKeyAlias = Alias.Builder.create(this, "BackupLogGroupKMSKeyAlias")
                .aliasName("alias/" + projectName + "-backup-logs-" + environment)
                .targetKey(backupLogGroupKmsKey)
                .build();

        // ------------------------------------------------------------------
        // CloudWatch log group for backup operations
        // ------------------------------------------------------------------
        LogGroup backupLogGroup = LogGroup.Builder.create(this, "BackupLogGroup")
                .logGroupName(logGroupName)
                .retention(RetentionDays.ONE_MONTH)
                .encryptionKey(backupLogGroupKmsKey)
                .removalPolicy(RemovalPolicy.RETAIN)
                .build();

        // ------------------------------------------------------------------
        // Access-log bucket (destination for BackupBucket's server access logs)
        // ------------------------------------------------------------------
        Bucket accessLogBucket = Bucket.Builder.create(this, "AccessLogBucket")
                .bucketName((projectName + "-access-logs-" + environment + "-" + randomIdSuffix))
                .encryption(BucketEncryption.S3_MANAGED)
                .blockPublicAccess(BlockPublicAccess.BLOCK_ALL)
                .lifecycleRules(List.of(LifecycleRule.builder()
                        .id("AccessLogLifecycle")
                        .enabled(true)
                        .expiration(Duration.days(90))
                        .transitions(List.of(Transition.builder()
                                .storageClass(StorageClass.INFREQUENT_ACCESS)
                                .transitionAfter(Duration.days(30))
                                .build()))
                        .build()))
                .removalPolicy(RemovalPolicy.RETAIN)
                .build();
        Tags.of(accessLogBucket).add("Purpose", "AccessLogs");

        // ------------------------------------------------------------------
        // Source bucket: users upload the files to back up here. It is separate
        // from the backups, and its files are never archived, because archived
        // objects cannot be copied.
        // ------------------------------------------------------------------
        Bucket sourceBucket = Bucket.Builder.create(this, "SourceBucket")
                .bucketName(projectName + "-source-" + environment + "-" + randomIdSuffix)
                .encryption(BucketEncryption.S3_MANAGED)
                .versioned(true)
                .blockPublicAccess(BlockPublicAccess.BLOCK_ALL)
                .lifecycleRules(List.of(LifecycleRule.builder()
                        .id("SourceLifecycleRule")
                        .enabled(true)
                        .noncurrentVersionExpiration(Duration.days(30))
                        .abortIncompleteMultipartUploadAfter(Duration.days(7))
                        .build()))
                .serverAccessLogsBucket(accessLogBucket)
                .serverAccessLogsPrefix("source-access-logs/")
                .removalPolicy(RemovalPolicy.RETAIN)
                .build();
        Tags.of(sourceBucket).add("Purpose", "BackupSource");

        // ------------------------------------------------------------------
        // Primary backup bucket
        // ------------------------------------------------------------------
        Bucket.Builder backupBucketBuilder = Bucket.Builder.create(this, "BackupBucket")
                .bucketName((projectName + "-backup-" + environment + "-" + randomIdSuffix))
                .encryption(BucketEncryption.S3_MANAGED)
                .bucketKeyEnabled(true)
                .versioned(true)
                .blockPublicAccess(BlockPublicAccess.BLOCK_ALL)
                .lifecycleRules(List.of(backupLifecycleRule("BackupLifecycleRule", cfg)))
                .serverAccessLogsBucket(accessLogBucket)
                .serverAccessLogsPrefix("backup-access-logs/")
                .removalPolicy(RemovalPolicy.RETAIN);

        // CreateIntelligentTiering condition
        if (cfg.enableIntelligentTiering) {
            backupBucketBuilder.intelligentTieringConfigurations(List.of(
                    IntelligentTieringConfiguration.builder()
                            .name("BackupIntelligentTiering")
                            .prefix("intelligent-tier/")
                            .archiveAccessTierTime(Duration.days(90))
                            .deepArchiveAccessTierTime(Duration.days(180))
                            .build()));
        }

        Bucket backupBucket = backupBucketBuilder.build();
        Tags.of(backupBucket).add("Purpose", "PrimaryBackup");

        // ------------------------------------------------------------------
        // SNS notification topic
        // ------------------------------------------------------------------
        // CloudWatch alarms cannot publish to a topic that uses the AWS-managed
        // aws/sns key, because that key's policy cannot be changed to allow them.
        Key notificationKmsKey = Key.Builder.create(this, "NotificationKMSKey")
                .description("KMS key for backup strategy SNS notifications")
                .removalPolicy(RemovalPolicy.DESTROY)
                .build();
        notificationKmsKey.addToResourcePolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .principals(List.<IPrincipal>of(new ServicePrincipal("cloudwatch.amazonaws.com")))
                .actions(List.of("kms:Decrypt", "kms:GenerateDataKey*"))
                .resources(List.of("*"))
                .build());

        Topic backupNotificationTopic = Topic.Builder.create(this, "BackupNotificationTopic")
                .topicName(projectName + "-backup-notifications-" + environment)
                .displayName("Backup Strategy Notifications")
                .masterKey(notificationKmsKey)
                .build();

        Map<String, Object> sourceAccountCondition = map(
                "StringEquals", map("aws:SourceAccount", this.getAccount()));

        backupNotificationTopic.addToResourcePolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .principals(List.<IPrincipal>of(
                        new ServicePrincipal("lambda.amazonaws.com"),
                        new ServicePrincipal("cloudwatch.amazonaws.com")))
                .actions(List.of("sns:Publish"))
                .resources(List.of(backupNotificationTopic.getTopicArn()))
                .conditions(sourceAccountCondition)
                .build());

        // CreateEmailSubscription condition
        if (!cfg.notificationEmail.isEmpty()) {
            backupNotificationTopic.addSubscription(new EmailSubscription(cfg.notificationEmail));
        }

        // ------------------------------------------------------------------
        // IAM role + Lambda function for backup orchestration
        // ------------------------------------------------------------------
        Role backupLambdaRole = Role.Builder.create(this, "BackupLambdaRole")
                .roleName(projectName + "-backup-lambda-role-" + environment)
                .assumedBy(new ServicePrincipal("lambda.amazonaws.com"))
                .managedPolicies(List.of(
                        ManagedPolicy.fromAwsManagedPolicyName("service-role/AWSLambdaBasicExecutionRole")))
                .build();

        backupLambdaRole.addToPolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of("s3:GetObject", "s3:GetObjectTagging", "s3:ListBucket"))
                .resources(List.of(sourceBucket.getBucketArn(), sourceBucket.arnForObjects("*")))
                .build());

        // No delete permissions: the Lambda can add backups but never remove them.
        backupLambdaRole.addToPolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of("s3:GetObject", "s3:PutObject", "s3:PutObjectTagging",
                        "s3:AbortMultipartUpload", "s3:ListBucket"))
                .resources(List.of(backupBucket.getBucketArn(), backupBucket.arnForObjects("*")))
                .build());

        notificationKmsKey.grantEncryptDecrypt(backupLambdaRole);

        backupLambdaRole.addToPolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of("sns:Publish"))
                .resources(List.of(backupNotificationTopic.getTopicArn()))
                .build());

        Map<String, Object> namespaceCondition = map(
                "StringEquals", map("cloudwatch:namespace", "BackupStrategy"));

        backupLambdaRole.addToPolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of("cloudwatch:PutMetricData"))
                .resources(List.of("*"))
                .conditions(namespaceCondition)
                .build());

        backupLambdaRole.addToPolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of("logs:CreateLogGroup", "logs:CreateLogStream", "logs:PutLogEvents",
                        "logs:DescribeLogGroups", "logs:DescribeLogStreams"))
                .resources(List.of(backupLogGroup.getLogGroupArn() + "*"))
                .build());

        backupLambdaRole.addToPolicy(PolicyStatement.Builder.create()
                .effect(Effect.ALLOW)
                .actions(List.of("kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:DescribeKey"))
                .resources(List.of(backupLogGroupKmsKey.getKeyArn()))
                .build());

        Map<String, String> lambdaEnv = new LinkedHashMap<>();
        lambdaEnv.put("SOURCE_BUCKET", sourceBucket.getBucketName());
        lambdaEnv.put("BACKUP_BUCKET", backupBucket.getBucketName());
        lambdaEnv.put("SNS_TOPIC_ARN", backupNotificationTopic.getTopicArn());
        lambdaEnv.put("PROJECT_NAME", projectName);
        lambdaEnv.put("ENVIRONMENT", environment);

        Function backupLambdaFunction = Function.Builder.create(this, "BackupLambdaFunction")
                .functionName(projectName + "-backup-orchestrator-" + environment)
                .runtime(Runtime.PYTHON_3_13)
                .handler("index.lambda_handler")
                .timeout(Duration.seconds(cfg.lambdaTimeoutSeconds))
                .memorySize(cfg.lambdaMemorySizeMb)
                .role(backupLambdaRole)
                .logGroup(backupLogGroup)
                // A failed run raises an error. Do not let Lambda repeat it: the
                // failure is reported, and the next scheduled run tries again.
                .retryAttempts(0)
                .code(Code.fromAsset("src/main/resources/lambda/backup-orchestrator"))
                .environment(lambdaEnv)
                .build();

        // ------------------------------------------------------------------
        // EventBridge schedules. Rule.addTarget() automatically grants
        // events.amazonaws.com permission to invoke the function, which is
        // what the original template's explicit EventBridgeRole /
        // *BackupLambdaPermission resources did by hand.
        // ------------------------------------------------------------------
        Rule dailyBackupRule = Rule.Builder.create(this, "DailyBackupRule")
                .ruleName(projectName + "-daily-backup-" + environment)
                .description("Daily incremental backup schedule")
                .schedule(Schedule.expression(cfg.dailyBackupSchedule))
                .enabled(true)
                .build();
        Map<String, Object> dailyInput = new LinkedHashMap<>();
        dailyInput.put("backup_type", "incremental");
        dailyInput.put("source_prefix", "daily/");
        dailyInput.put("triggered_by", "eventbridge_daily");
        dailyBackupRule.addTarget(new LambdaFunction(backupLambdaFunction,
                LambdaFunctionProps.builder().event(RuleTargetInput.fromObject(dailyInput)).build()));

        Rule weeklyBackupRule = Rule.Builder.create(this, "WeeklyBackupRule")
                .ruleName(projectName + "-weekly-backup-" + environment)
                .description("Weekly full backup schedule")
                .schedule(Schedule.expression(cfg.weeklyBackupSchedule))
                .enabled(true)
                .build();
        Map<String, Object> weeklyInput = new LinkedHashMap<>();
        weeklyInput.put("backup_type", "full");
        weeklyInput.put("source_prefix", "weekly/");
        weeklyInput.put("triggered_by", "eventbridge_weekly");
        weeklyBackupRule.addTarget(new LambdaFunction(backupLambdaFunction,
                LambdaFunctionProps.builder().event(RuleTargetInput.fromObject(weeklyInput)).build()));

        // ------------------------------------------------------------------
        // CloudWatch alarms
        // ------------------------------------------------------------------
        Map<String, String> deploymentDimensions = Map.of("Project", projectName, "Environment", environment);

        Alarm backupFailureAlarm = Alarm.Builder.create(this, "BackupFailureAlarm")
                .alarmName(projectName + "-backup-failure-" + environment)
                .alarmDescription("Alert when backup operations fail")
                .metric(Metric.Builder.create()
                        .namespace("BackupStrategy").metricName("BackupFailure")
                        .dimensionsMap(deploymentDimensions)
                        .statistic("Sum").period(Duration.minutes(5)).build())
                .evaluationPeriods(1)
                .threshold(1)
                .comparisonOperator(ComparisonOperator.GREATER_THAN_OR_EQUAL_TO_THRESHOLD)
                // No data only means that no backup ran in this period.
                .treatMissingData(TreatMissingData.NOT_BREACHING)
                .build();
        backupFailureAlarm.addAlarmAction(new SnsAction(backupNotificationTopic));

        Alarm backupDurationAlarm = Alarm.Builder.create(this, "BackupDurationAlarm")
                .alarmName(projectName + "-backup-duration-" + environment)
                .alarmDescription("Alert when a backup uses over 80% of the Lambda timeout")
                .metric(Metric.Builder.create()
                        .namespace("BackupStrategy").metricName("BackupDuration")
                        .dimensionsMap(deploymentDimensions)
                        .statistic("Maximum").period(Duration.minutes(5)).build())
                .evaluationPeriods(1)
                .threshold(cfg.lambdaTimeoutSeconds * 0.8)
                .comparisonOperator(ComparisonOperator.GREATER_THAN_THRESHOLD)
                .treatMissingData(TreatMissingData.NOT_BREACHING)
                .build();
        backupDurationAlarm.addAlarmAction(new SnsAction(backupNotificationTopic));

        Alarm lambdaErrorAlarm = Alarm.Builder.create(this, "LambdaErrorAlarm")
                .alarmName(projectName + "-lambda-errors-" + environment)
                .alarmDescription("Alert when Lambda function encounters errors")
                .metric(backupLambdaFunction.metricErrors(MetricOptions.builder()
                        .period(Duration.minutes(5)).statistic("Sum").build()))
                .evaluationPeriods(1)
                .threshold(1)
                .comparisonOperator(ComparisonOperator.GREATER_THAN_OR_EQUAL_TO_THRESHOLD)
                .treatMissingData(TreatMissingData.NOT_BREACHING)
                .build();
        lambdaErrorAlarm.addAlarmAction(new SnsAction(backupNotificationTopic));

        Alarm lambdaThrottleAlarm = Alarm.Builder.create(this, "LambdaThrottleAlarm")
                .alarmName(projectName + "-lambda-throttles-" + environment)
                .alarmDescription("Alert when Lambda function is throttled")
                .metric(backupLambdaFunction.metricThrottles(MetricOptions.builder()
                        .period(Duration.minutes(5)).statistic("Sum").build()))
                .evaluationPeriods(1)
                .threshold(1)
                .comparisonOperator(ComparisonOperator.GREATER_THAN_OR_EQUAL_TO_THRESHOLD)
                .treatMissingData(TreatMissingData.NOT_BREACHING)
                .build();
        lambdaThrottleAlarm.addAlarmAction(new SnsAction(backupNotificationTopic));

        Metric s3StandardSizeMetric = Metric.Builder.create()
                .namespace("AWS/S3").metricName("BucketSizeBytes")
                .dimensionsMap(Map.of("BucketName", backupBucket.getBucketName(), "StorageType", "StandardStorage"))
                .statistic("Average").period(Duration.days(1)).build();

        Alarm s3BucketSizeAlarm = Alarm.Builder.create(this, "S3BucketSizeAlarm")
                .alarmName(projectName + "-s3-bucket-size-" + environment)
                .alarmDescription("Alert when S3 bucket size exceeds threshold")
                .metric(s3StandardSizeMetric)
                .evaluationPeriods(1)
                .threshold(107374182400.0) // 100 GB in bytes
                .comparisonOperator(ComparisonOperator.GREATER_THAN_THRESHOLD)
                .treatMissingData(TreatMissingData.NOT_BREACHING)
                .build();
        s3BucketSizeAlarm.addAlarmAction(new SnsAction(backupNotificationTopic));

        // ------------------------------------------------------------------
        // CloudWatch dashboard
        // ------------------------------------------------------------------
        Dashboard backupDashboard = Dashboard.Builder.create(this, "BackupDashboard")
                .dashboardName(projectName + "-backup-strategy-" + environment)
                .build();

        GraphWidget successWidget = GraphWidget.Builder.create()
                .title("Backup Success Rate").width(12).height(6)
                .left(List.<IMetric>of(
                        metricFor(cfg, "BackupSuccess", "incremental", "Sum"),
                        metricFor(cfg, "BackupSuccess", "full", "Sum"),
                        metricFor(cfg, "BackupSuccess", "validation", "Sum")))
                .build();

        GraphWidget durationWidget = GraphWidget.Builder.create()
                .title("Backup Duration (Seconds)").width(12).height(6)
                .left(List.<IMetric>of(
                        metricFor(cfg, "BackupDuration", "incremental", "Average"),
                        metricFor(cfg, "BackupDuration", "full", "Average"),
                        metricFor(cfg, "BackupDuration", "validation", "Average")))
                .build();

        backupDashboard.addWidgets(successWidget, durationWidget);

        GraphWidget objectsWidget = GraphWidget.Builder.create()
                .title("Objects Backed Up").width(12).height(6)
                .left(List.<IMetric>of(
                        metricFor(cfg, "ObjectsBackedUp", "incremental", "Sum"),
                        metricFor(cfg, "ObjectsBackedUp", "full", "Sum")))
                .build();

        GraphWidget storageWidget = GraphWidget.Builder.create()
                .title("Storage Distribution by Class").width(12).height(6)
                .left(List.<IMetric>of(
                        s3StorageMetric(backupBucket, "StandardStorage"),
                        s3StorageMetric(backupBucket, "StandardIAStorage"),
                        s3StorageMetric(backupBucket, "GlacierStorage"),
                        s3StorageMetric(backupBucket, "DeepArchiveStorage")))
                .build();

        backupDashboard.addWidgets(objectsWidget, storageWidget);

        GraphWidget lambdaPerfWidget = GraphWidget.Builder.create()
                .title("Lambda Function Performance").width(12).height(6)
                .left(List.<IMetric>of(
                        backupLambdaFunction.metricDuration(),
                        backupLambdaFunction.metricErrors(),
                        backupLambdaFunction.metricThrottles()))
                .build();

        LogQueryWidget errorLogsWidget = LogQueryWidget.Builder.create()
                .title("Recent Backup Errors")
                .logGroupNames(List.of(backupLogGroup.getLogGroupName()))
                .queryLines(List.of(
                        "fields @timestamp, @message",
                        "filter @message like /ERROR/",
                        "sort @timestamp desc",
                        "limit 20"))
                .width(12).height(6)
                .view(LogQueryVisualizationType.TABLE)
                .build();

        backupDashboard.addWidgets(lambdaPerfWidget, errorLogsWidget);

        // ------------------------------------------------------------------
        // Cross-region replication to the bucket in DisasterRecoveryStack
        // ------------------------------------------------------------------
        if (cfg.enableCrossRegionReplication) {
            if (cfg.disasterRecoveryRegion.equals(this.getRegion())) {
                throw new IllegalArgumentException("disasterRecoveryRegion must differ from the primary region ("
                        + this.getRegion() + ")");
            }

            IBucket drBucket = Bucket.fromBucketName(this, "DRBucket",
                    DisasterRecoveryStack.bucketName(cfg, this.getAccount()));

            Role crossRegionReplicationRole = Role.Builder.create(this, "CrossRegionReplicationRole")
                    .roleName(projectName + "-replication-role-" + environment)
                    .assumedBy(new ServicePrincipal("s3.amazonaws.com"))
                    .build();

            crossRegionReplicationRole.addToPolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of("s3:GetReplicationConfiguration", "s3:ListBucket"))
                    .resources(List.of(backupBucket.getBucketArn()))
                    .build());
            crossRegionReplicationRole.addToPolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of("s3:GetObjectVersionForReplication", "s3:GetObjectVersionAcl",
                            "s3:GetObjectVersionTagging"))
                    .resources(List.of(backupBucket.arnForObjects("*")))
                    .build());
            crossRegionReplicationRole.addToPolicy(PolicyStatement.Builder.create()
                    .effect(Effect.ALLOW)
                    .actions(List.of("s3:ReplicateObject", "s3:ReplicateDelete", "s3:ReplicateTags"))
                    .resources(List.of(drBucket.arnForObjects("*")))
                    .build());

            Map<String, Object> destination = map(
                    "Bucket", drBucket.getBucketArn(),
                    "StorageClass", "STANDARD_IA",
                    "ReplicationTime", map("Status", "Enabled", "Time", map("Minutes", 15)),
                    "Metrics", map("Status", "Enabled", "EventThreshold", map("Minutes", 15)));

            Map<String, Object> replicationRule = map(
                    "Id", "backup-replication-rule",
                    "Status", "Enabled",
                    "Priority", 1,
                    "Filter", map("Prefix", "backups/"),
                    // Required with Filter. Disabled so that deletions in the
                    // primary bucket do not hide the DR copies.
                    "DeleteMarkerReplication", map("Status", "Disabled"),
                    "Destination", destination);

            Map<String, Object> replicationConfig = map(
                    "Role", crossRegionReplicationRole.getRoleArn(),
                    "Rules", List.of(replicationRule));

            CfnBucket cfnBackupBucket = (CfnBucket) backupBucket.getNode().getDefaultChild();
            cfnBackupBucket.addPropertyOverride("ReplicationConfiguration", replicationConfig);

            output("CrossRegionReplicationRoleArn", "ARN of the cross-region replication role",
                    crossRegionReplicationRole.getRoleArn());
            output("DRS3ConsoleURL", "URL to view the DR bucket in the S3 console",
                    "https://s3.console.aws.amazon.com/s3/buckets/" + drBucket.getBucketName()
                            + "?region=" + cfg.disasterRecoveryRegion + "&tab=objects");
        }

        // ------------------------------------------------------------------
        // Outputs
        // ------------------------------------------------------------------
        output("SourceBucketName", "Name of the S3 bucket to upload files to", sourceBucket.getBucketName());
        output("BackupBucketName", "Name of the primary backup S3 bucket", backupBucket.getBucketName());
        output("BackupBucketArn", "ARN of the primary backup S3 bucket", backupBucket.getBucketArn());
        output("AccessLogBucketName", "Name of the access log S3 bucket", accessLogBucket.getBucketName());
        output("BackupLambdaFunctionName", "Name of the backup orchestration Lambda function", backupLambdaFunction.getFunctionName());
        output("BackupLambdaFunctionArn", "ARN of the backup orchestration Lambda function", backupLambdaFunction.getFunctionArn());
        output("BackupNotificationTopicArn", "ARN of the backup notification SNS topic", backupNotificationTopic.getTopicArn());
        output("DailyBackupRuleName", "Name of the daily backup EventBridge rule", dailyBackupRule.getRuleName());
        output("WeeklyBackupRuleName", "Name of the weekly backup EventBridge rule", weeklyBackupRule.getRuleName());
        output("BackupLogGroupName", "Name of the backup CloudWatch log group", backupLogGroup.getLogGroupName());
        output("BackupDashboardURL", "URL to the backup strategy CloudWatch dashboard",
                "https://" + this.getRegion() + ".console.aws.amazon.com/cloudwatch/home?region=" + this.getRegion()
                        + "#dashboards:name=" + backupDashboard.getDashboardName());
        output("BackupLogGroupKMSKeyId", "KMS Key ID for CloudWatch logs encryption", backupLogGroupKmsKey.getKeyId());
        output("BackupLogGroupKMSKeyAliasName", "KMS Key Alias for CloudWatch logs encryption", backupLogGroupKmsKeyAlias.getAliasName());
        output("BackupLambdaRoleArn", "ARN of the backup Lambda execution role", backupLambdaRole.getRoleArn());
        output("S3ConsoleURL", "URL to view the backup bucket in the S3 console",
                "https://s3.console.aws.amazon.com/s3/buckets/" + backupBucket.getBucketName()
                        + "?region=" + this.getRegion() + "&tab=objects");
        output("CloudWatchAlarmsURL", "URL to view backup monitoring alarms",
                "https://" + this.getRegion() + ".console.aws.amazon.com/cloudwatch/home?region=" + this.getRegion()
                        + "#alarmsV2:search=" + projectName + "-backup");
        output("CloudWatchLogsURL", "URL to view backup operation logs",
                "https://" + this.getRegion() + ".console.aws.amazon.com/cloudwatch/home?region=" + this.getRegion()
                        + "#logsV2:log-groups/log-group/" + backupLogGroup.getLogGroupName());
        output("LambdaConsoleURL", "URL to view the backup Lambda function",
                "https://" + this.getRegion() + ".console.aws.amazon.com/lambda/home?region=" + this.getRegion()
                        + "#/functions/" + backupLambdaFunction.getFunctionName());
        output("SNSConsoleURL", "URL to view backup notification topic",
                "https://" + this.getRegion() + ".console.aws.amazon.com/sns/v3/home?region=" + this.getRegion()
                        + "#/topic/" + backupNotificationTopic.getTopicArn());
        output("LifecyclePolicyDetails", "Storage lifecycle transitions configured",
                "Standard -> IA (" + cfg.transitionToIADays + "d) -> Glacier (" + cfg.transitionToGlacierDays
                        + "d) -> Deep Archive (" + cfg.transitionToDeepArchiveDays + "d)");
    }

    /** Moves backups to cheaper storage as they age; shared with the DR bucket. */
    static LifecycleRule backupLifecycleRule(String id, Config cfg) {
        return LifecycleRule.builder()
                .id(id)
                .enabled(true)
                .transitions(List.of(
                        Transition.builder().storageClass(StorageClass.INFREQUENT_ACCESS)
                                .transitionAfter(Duration.days(cfg.transitionToIADays)).build(),
                        Transition.builder().storageClass(StorageClass.GLACIER)
                                .transitionAfter(Duration.days(cfg.transitionToGlacierDays)).build(),
                        Transition.builder().storageClass(StorageClass.DEEP_ARCHIVE)
                                .transitionAfter(Duration.days(cfg.transitionToDeepArchiveDays)).build()))
                .noncurrentVersionTransitions(List.of(
                        NoncurrentVersionTransition.builder().storageClass(StorageClass.INFREQUENT_ACCESS)
                                .transitionAfter(Duration.days(cfg.transitionToIADays)).build(),
                        NoncurrentVersionTransition.builder().storageClass(StorageClass.GLACIER)
                                .transitionAfter(Duration.days(cfg.transitionToGlacierDays)).build()))
                .noncurrentVersionExpiration(Duration.days(cfg.retainObjectsAfterDeletionDays))
                .abortIncompleteMultipartUploadAfter(Duration.days(7))
                .build();
    }

    private void output(String id, String description, String value) {
        CfnOutput.Builder.create(this, id)
                .description(description)
                .value(value)
                .exportName(this.getStackName() + "-" + id)
                .build();
    }

    /**
     * Builds a {@code Map<String, Object>} from alternating key/value
     * arguments. Used instead of {@code Map.of(...)} everywhere a value can
     * be a nested map (CFN-style property overrides, IAM condition blocks),
     * since {@code Map.of} fixes a single value type per call and doesn't
     * mix well with heterogeneous / nested values.
     */
    private static Map<String, Object> map(Object... keyValuePairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < keyValuePairs.length; i += 2) {
            result.put((String) keyValuePairs[i], keyValuePairs[i + 1]);
        }
        return result;
    }

    private static Metric metricFor(Config cfg, String metricName, String backupType, String statistic) {
        return Metric.Builder.create()
                .namespace("BackupStrategy")
                .metricName(metricName)
                .dimensionsMap(Map.of(
                        "Project", cfg.projectName, "Environment", cfg.environment, "BackupType", backupType))
                .statistic(statistic)
                .period(Duration.minutes(5))
                .build();
    }

    private static Metric s3StorageMetric(Bucket bucket, String storageType) {
        return Metric.Builder.create()
                .namespace("AWS/S3")
                .metricName("BucketSizeBytes")
                .dimensionsMap(Map.of("BucketName", bucket.getBucketName(), "StorageType", storageType))
                .statistic("Average")
                .period(Duration.days(1))
                .build();
    }
}
