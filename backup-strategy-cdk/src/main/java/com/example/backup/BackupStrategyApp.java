package com.example.backup;

import software.amazon.awscdk.App;
import software.amazon.awscdk.Environment;
import software.amazon.awscdk.StackProps;

/**
 * Entry point. Mirrors the flexibility of the original template's
 * {@code Parameters} block via CDK context values, so behavior can still be
 * tuned per-deploy, e.g.:
 *
 * <pre>
 *   cdk deploy --all \
 *     -c projectName=my-backups \
 *     -c environment=prod \
 *     -c notificationEmail=ops@example.com \
 *     -c enableCrossRegionReplication=false
 * </pre>
 *
 * Any value not supplied on the command line (or in cdk.json/cdk.context.json)
 * falls back to the default in {@link BackupStrategyStack.Config}.
 */
public class BackupStrategyApp {

    public static void main(final String[] args) {
        App app = new App();

        BackupStrategyStack.Config config = new BackupStrategyStack.Config();
        config.projectName = context(app, "projectName", config.projectName);
        config.environment = context(app, "environment", config.environment);
        config.notificationEmail = context(app, "notificationEmail", config.notificationEmail);
        config.enableIntelligentTiering = contextBool(app, "enableIntelligentTiering", config.enableIntelligentTiering);
        config.retainObjectsAfterDeletionDays = contextInt(app, "retainObjectsAfterDeletionDays", config.retainObjectsAfterDeletionDays);
        config.transitionToIADays = contextInt(app, "transitionToIADays", config.transitionToIADays);
        config.transitionToGlacierDays = contextInt(app, "transitionToGlacierDays", config.transitionToGlacierDays);
        config.transitionToDeepArchiveDays = contextInt(app, "transitionToDeepArchiveDays", config.transitionToDeepArchiveDays);
        config.lambdaTimeoutSeconds = contextInt(app, "lambdaTimeoutSeconds", config.lambdaTimeoutSeconds);
        config.lambdaMemorySizeMb = contextInt(app, "lambdaMemorySizeMb", config.lambdaMemorySizeMb);
        config.dailyBackupSchedule = context(app, "dailyBackupSchedule", config.dailyBackupSchedule);
        config.weeklyBackupSchedule = context(app, "weeklyBackupSchedule", config.weeklyBackupSchedule);
        config.enableCrossRegionReplication = contextBool(app, "enableCrossRegionReplication", config.enableCrossRegionReplication);
        config.disasterRecoveryRegion = context(app, "disasterRecoveryRegion", config.disasterRecoveryRegion);

        String account = System.getenv("CDK_DEFAULT_ACCOUNT");

        BackupStrategyStack backupStack = new BackupStrategyStack(app, "BackupStrategyStack",
                StackProps.builder()
                        .env(Environment.builder()
                                .account(account)
                                .region(System.getenv("CDK_DEFAULT_REGION"))
                                .build())
                        .description("Scheduled S3 backups with lifecycle transitions to Glacier "
                                + "storage classes, monitoring and notifications")
                        .build(),
                config);

        if (config.enableCrossRegionReplication) {
            DisasterRecoveryStack drStack = new DisasterRecoveryStack(app, "BackupStrategyDRStack",
                    StackProps.builder()
                            .env(Environment.builder()
                                    .account(account)
                                    .region(config.disasterRecoveryRegion)
                                    .build())
                            .description("Replica of the backup bucket in a second region")
                            .build(),
                    config);
            // The DR bucket must exist before replication to it can be set up.
            backupStack.addDependency(drStack);
        }

        app.synth();
    }

    private static String context(App app, String key, String fallback) {
        Object value = app.getNode().tryGetContext(key);
        return value == null ? fallback : value.toString();
    }

    private static boolean contextBool(App app, String key, boolean fallback) {
        Object value = app.getNode().tryGetContext(key);
        return value == null ? fallback : Boolean.parseBoolean(value.toString());
    }

    private static int contextInt(App app, String key, int fallback) {
        Object value = app.getNode().tryGetContext(key);
        return value == null ? fallback : Integer.parseInt(value.toString());
    }
}
