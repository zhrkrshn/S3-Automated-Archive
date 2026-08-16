# Backup Strategy — AWS CDK (Java)

CDK (v2) Java port of the `cloudformation.yaml` backup-strategy template:
an encrypted/versioned S3 backup bucket with a Standard → IA → Glacier →
Deep Archive lifecycle (plus optional Intelligent-Tiering), a dedicated
access-log bucket, a KMS-encrypted CloudWatch log group, an SNS topic
(with optional email subscription), a Lambda backup orchestrator on daily and 
weekly EventBridge schedules, CloudWatch alarms + dashboard, and an
optional cross-region-style DR bucket with S3 replication.

## Project layout

```
pom.xml                                          Maven build (aws-cdk-lib, constructs)
cdk.json                                          CDK app entry point + context defaults
src/main/java/com/example/backup/
  BackupStrategyApp.java                          Entry point; reads CDK context overrides
  BackupStrategyStack.java                        All resources (this is the whole stack)
src/main/resources/lambda/
  backup-orchestrator/index.py                    Backup Lambda (verbatim from the template)
  random-id/index.py                              Custom-resource handler for unique naming
```

## Prerequisites

* Java 11+ and Maven
* Node.js + the AWS CDK CLI: `npm install -g aws-cdk`
* An AWS account bootstrapped for CDK: `cdk bootstrap`

This project could not be compiled or `cdk synth`'d in the sandbox that
produced it (no network access to Maven Central / npm), so treat it as
carefully-written-but-unverified and run a `mvn -q compile` / `cdk synth`
locally before deploying.

## Deploying

```bash
cd backup-strategy-cdk
cdk synth
cdk deploy
```

All CloudFormation `Parameters` from the original template are available
as CDK context values (`-c key=value`), with the same defaults:

```bash
cdk deploy \
  -c projectName=my-backups \
  -c environment=prod \
  -c notificationEmail=ops@example.com \
  -c enableIntelligentTiering=true \
  -c retainObjectsAfterDeletionDays=2555 \
  -c transitionToIADays=30 \
  -c transitionToGlacierDays=90 \
  -c transitionToDeepArchiveDays=365 \
  -c lambdaTimeoutSeconds=300 \
  -c lambdaMemorySizeMb=256 \
  -c dailyBackupSchedule="cron(0 2 * * ? *)" \
  -c weeklyBackupSchedule="cron(0 1 ? * SUN *)" \
  -c enableCrossRegionReplication=true \
  -c disasterRecoveryRegion=us-west-2
```

Values are validated in `BackupStrategyStack.Config#validate()` against
the same allowed-values / min / max rules the CloudFormation parameters
declared (invalid input fails fast with an `IllegalArgumentException`
during synth, the CDK equivalent of a CloudFormation parameter
constraint violation).

## Translation notes (CloudFormation → CDK)

* **Parameters → `Config` fields.** CDK resolves these at synth time
  (via `-c` context or defaults) rather than CloudFormation's deploy-time
  parameter prompts — the idiomatic CDK equivalent.
* **Conditions → plain `if` statements** in Java, since `Config` values
  are already known when the app synthesizes (`CreateIntelligentTiering`,
  `CreateCrossRegionReplication`, `CreateEmailSubscription`, etc.).
* **`RandomId` custom resource** is reimplemented against the CDK
  `Provider` framework (`software.amazon.awscdk.customresources.Provider`)
  instead of the original inline Lambda's hand-rolled `cfnresponse`
  signaling. That trick only works for literal `ZipFile` code embedded
  directly in a CloudFormation template (CloudFormation auto-injects the
  `cfnresponse` module for those); it doesn't work for CDK-packaged
  assets, so the handler in `lambda/random-id/index.py` just returns a
  `{"Data": {...}}` dict and lets the `Provider` framework handle
  signaling.
* **`IntelligentTieringConfig` and `BackupBucketReplication`** in the
  original template both re-declare `AWS::S3::Bucket` with the *same*
  `BucketName` as `BackupBucket` purely to bolt extra properties onto it
  — two CloudFormation resources can't really own one physical bucket.
  Here, Intelligent-Tiering is passed directly as an L2 `Bucket` prop,
  and the replication configuration is attached via an L1 property
  override on the *same* `BackupBucket` construct — both more correct
  and more idiomatic CDK than the original's two-resources-one-bucket
  pattern.
* **DR bucket stays in the same stack/region** as the primary bucket,
  matching what the original single-stack template actually deploys
  (the `DisasterRecoveryRegion` parameter was informational/documentation
  only — it never caused a resource to be created in another region).
  True cross-*region* redundancy needs a second stack deployed with
  `env.region` set to the DR region (e.g. via CodePipeline or a second
  `cdk deploy`), which is out of scope for a single-stack port.
* **EventBridge → Lambda permissions** are handled automatically by
  `Rule.addTarget(...)`, which grants `events.amazonaws.com` invoke
  permission on the rule's ARN — the CDK equivalent of the original's
  explicit `EventBridgeRole` + `Daily/WeeklyBackupLambdaPermission`
  resources, without needing to declare them by hand.
* **Tags** are applied once at the stack level
  (`Tags.of(this).add("Project", ...)` / `"Environment"`) and cascade to
  every taggable resource, replacing the repeated per-resource `Tags:`
  blocks in the YAML. A couple of resources also get a `Purpose` tag to
  match the original (e.g. `PrimaryBackup`, `AccessLogs`,
  `DisasterRecovery`).

## Known template quirk carried over

The `BackupFailureAlarm` and `BackupDurationAlarm` alarms watch the
`BackupStrategy` namespace's `BackupSuccess` / `BackupDuration` metrics
*without* a `BackupType` dimension, exactly as the original template did
— even though every data point the Lambda publishes includes a
`BackupType` dimension. This was preserved for fidelity; you may want to
either publish an additional no-dimension metric from the Lambda, or add
a `BackupType` dimension to these two alarms, depending on which backup
type(s) you actually want alarms on.
