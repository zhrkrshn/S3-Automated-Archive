package com.example.backup;

import software.amazon.awscdk.CfnOutput;
import software.amazon.awscdk.RemovalPolicy;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.Tags;
import software.amazon.awscdk.services.s3.BlockPublicAccess;
import software.amazon.awscdk.services.s3.Bucket;
import software.amazon.awscdk.services.s3.BucketEncryption;
import software.constructs.Construct;

import java.util.List;

/**
 * The disaster recovery bucket, in its own stack because a CloudFormation
 * stack can only create resources in one region. {@link BackupStrategyStack}
 * replicates backups to it.
 */
public class DisasterRecoveryStack extends Stack {

    public DisasterRecoveryStack(final Construct scope, final String id, final StackProps props,
            final BackupStrategyStack.Config cfg) {
        super(scope, id, props);
        cfg.validate();

        Tags.of(this).add("Project", cfg.projectName);
        Tags.of(this).add("Environment", cfg.environment);

        Bucket drBucket = Bucket.Builder.create(this, "DRBucket")
                .bucketName(bucketName(cfg, this.getAccount()))
                .encryption(BucketEncryption.S3_MANAGED)
                .bucketKeyEnabled(true)
                .versioned(true)
                .blockPublicAccess(BlockPublicAccess.BLOCK_ALL)
                .lifecycleRules(List.of(BackupStrategyStack.backupLifecycleRule("DRBackupLifecycleRule", cfg)))
                .removalPolicy(RemovalPolicy.RETAIN)
                .build();
        Tags.of(drBucket).add("Purpose", "DisasterRecovery");

        CfnOutput.Builder.create(this, "DRBucketName")
                .description("Name of the disaster recovery S3 bucket")
                .value(drBucket.getBucketName())
                .build();
    }

    /**
     * Both stacks work out this name independently, because CloudFormation
     * cannot pass values between regions. The account ID makes it unique.
     */
    static String bucketName(final BackupStrategyStack.Config cfg, final String account) {
        return cfg.projectName + "-dr-" + cfg.environment + "-" + cfg.disasterRecoveryRegion + "-" + account;
    }
}
