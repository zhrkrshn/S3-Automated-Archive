# S3 Automated Archive

An AWS CDK (v2) app, written in Java, that sets up scheduled S3 backups in a
single stack. A Lambda function copies objects into a `backups/` folder on a
daily and weekly schedule, S3 moves them to cheaper storage as they age, and
CloudWatch and SNS report on the results.

It is a port of an existing CloudFormation template, which is not included in
this repository.

> [!WARNING]
> **This project does not build or deploy as committed.** Fix the
> [blocking issues](#blocking-issues) first. The backup Lambda is also
> demo-grade: it copies **at most 10 objects per run**. Do not rely on it for
> real data without reading [Known issues](#known-issues).

## Contents

- [How it works](#how-it-works)
- [What gets created](#what-gets-created)
- [Getting started](#getting-started)
- [Configuration](#configuration)
- [Running a backup manually](#running-a-backup-manually)
- [Removing the stack](#removing-the-stack)
- [Known issues](#known-issues)
- [Project layout](#project-layout)
- [Differences from the CloudFormation template](#differences-from-the-cloudformation-template)

## How it works

```mermaid
flowchart LR
    EB["EventBridge<br/>daily + weekly"] --> L["Backup Lambda"]
    L -->|"copies daily/ and weekly/<br/>into backups/"| B[("Backup bucket")]
    B -->|"optional replication<br/>of backups/"| DR[("DR bucket")]
    L -->|metrics| CW["CloudWatch<br/>alarms + dashboard"]
    L -->|result| SNS["SNS topic<br/>optional email"]
    CW -->|alerts| SNS
```

1. **You upload files** to the backup bucket under `daily/` or `weekly/`.
   Nothing in this project puts them there for you.
2. **EventBridge starts the Lambda** on a schedule:

   | Schedule | Default time (UTC) | Copies from | Backup type |
   |---|---|---|---|
   | Daily | 02:00 every day | `daily/` | `incremental` |
   | Weekly | 01:00 every Sunday | `weekly/` | `full` |

3. **The Lambda copies the objects** within the same bucket, to
   `backups/<type>/<timestamp>/<original key>`.
4. **It reports the result** as CloudWatch metrics and an SNS message.
5. **S3 moves objects to cheaper storage** as they age:

   | Object age | Storage class |
   |---|---|
   | 0 days | Standard |
   | 30 days | Standard-IA |
   | 90 days | Glacier |
   | 365 days | Deep Archive |

   This applies to the whole bucket, including `daily/` and `weekly/`. Current
   objects never expire. Old versions are deleted after 2,555 days (about 7 years).

## What gets created

| Resource | Purpose |
|---|---|
| Backup bucket | Holds source files and backups. Encrypted, versioned, no public access. |
| Access-log bucket | Stores the backup bucket's access logs for 90 days. |
| DR bucket (optional, on by default) | Receives a replica of `backups/`. **Same region as the primary**; see [Known issues](#known-issues). |
| Backup Lambda (Python) | Runs the backups. |
| Two EventBridge rules | Start the daily and weekly backups. |
| SNS topic | Sends notifications, by email if you provide an address. |
| Five CloudWatch alarms | Backup failure, backup duration, Lambda errors, Lambda throttles, and Standard storage above 100 GB. |
| CloudWatch dashboard | Backup results, storage by class, and Lambda performance. |
| KMS key and log group | An encrypted log group with 30-day retention. |

The stack also creates the supporting IAM roles and a small helper Lambda that
generates a random suffix, so that bucket names are unique.

## Getting started

### Prerequisites

- Java 11 or later, and Maven
- Node.js and the AWS CDK CLI: `npm install -g aws-cdk`
- AWS credentials for the target account
- An account and region bootstrapped for CDK: `cdk bootstrap`

### Deploy

After fixing the [blocking issues](#blocking-issues), run these from the
`backup-strategy-cdk` directory:

```bash
cd backup-strategy-cdk
cdk synth     # build and generate the CloudFormation template
cdk deploy \
  -c projectName=my-backups \
  -c environment=prod \
  -c notificationEmail=ops@example.com
```

If you set an email address, AWS sends a confirmation message. Notifications
start only after you confirm it.

When deployment finishes, the stack outputs list the bucket names, the Lambda
name, and links to the dashboard, alarms, and logs.

## Configuration

Set any option with `-c key=value`. Every option has a default, and an invalid
value stops the build with an error. Pass the same options on every deploy;
any you leave out return to their defaults.

**General**

| Option | Default | Allowed values |
|---|---|---|
| `projectName` | `backup-strategy` | Lowercase letters, numbers, hyphens |
| `environment` | `dev` | `dev`, `test`, `staging`, `prod` |
| `notificationEmail` | *(none)* | An email address |

**Schedules**

| Option | Default | Allowed values |
|---|---|---|
| `dailyBackupSchedule` | `cron(0 2 * * ? *)` | EventBridge schedule expression, in UTC |
| `weeklyBackupSchedule` | `cron(0 1 ? * SUN *)` | EventBridge schedule expression, in UTC |

**Storage and retention**

| Option | Default | Allowed values |
|---|---|---|
| `transitionToIADays` | `30` | 1–365 (S3 itself requires at least 30) |
| `transitionToGlacierDays` | `90` | 30–730 |
| `transitionToDeepArchiveDays` | `365` | 90–3650 |
| `retainObjectsAfterDeletionDays` | `2555` | 365–10000. Days to keep old or deleted versions. |
| `enableIntelligentTiering` | `true` | `true`, `false`. Affects only `intelligent-tier/`, which the Lambda never writes to. |

**Lambda**

| Option | Default | Allowed values |
|---|---|---|
| `lambdaTimeoutSeconds` | `300` | 60–900 |
| `lambdaMemorySizeMb` | `256` | 128–3008 |

**Disaster recovery**

| Option | Default | Allowed values |
|---|---|---|
| `enableCrossRegionReplication` | `true` | `true`, `false` |
| `disasterRecoveryRegion` | `us-west-2` | `us-east-1`, `us-east-2`, `us-west-1`, `us-west-2`, `eu-west-1`, `eu-central-1`, `ap-southeast-1`, `ap-northeast-1`. **Does not move the DR bucket.** |

## Running a backup manually

The Lambda is named `<projectName>-backup-orchestrator-<environment>`. This
example does a dry run, which copies nothing and sends no notification but
still records metrics:

```bash
aws lambda invoke \
  --function-name backup-strategy-backup-orchestrator-dev \
  --cli-binary-format raw-in-base64-out \
  --payload '{"backup_type": "incremental", "source_prefix": "daily/", "dry_run": true}' \
  response.json
```

| Field | Default | Meaning |
|---|---|---|
| `backup_type` | `incremental` | One of the types below |
| `source_prefix` | `data/` | Folder to back up |
| `dry_run` | `false` | Count objects without copying them |

| Backup type | What it does today |
|---|---|
| `incremental`, `full` | Copies up to 10 objects. The two behave identically; only the label differs. |
| `validation` | Always passes without checking any backups (see [Known issues](#known-issues)). |
| `restore_test` | Lists Glacier and Deep Archive objects among the first 5 backups. Restores nothing. |

## Removing the stack

```bash
cdk destroy
```

To protect your data, **the buckets, KMS key, and log group are kept** and
continue to incur charges until you delete them yourself. The log group has a
fixed name, so delete it before redeploying with the same `projectName` and
`environment`.

## Known issues

The blocking issues were found by building the project, generating its template,
and checking that template with `cfn-lint`. The rest come from reading the code.
The stack has not been deployed to AWS.

### Blocking issues

| # | Problem | Where | Fix |
|---|---|---|---|
| 1 | Maven cannot read `pom.xml`, because XML comments may not contain `--`. | The `cdk --version` comment in `pom.xml` | Reword the comment. |
| 2 | `cdk synth` fails because the ID `BackupLogGroupKMSKeyAlias` is used twice. | `BackupStrategyStack.java`, outputs section | Rename the output. |
| 3 | CloudFormation does not support `CloudWatchConfigurations` on S3 buckets. | `BackupStrategyStack.java`, primary bucket section | Remove the override. |
| 4 | The backup bucket and the replication role's policy depend on each other. | `BackupStrategyStack.java`, replication section | Remove the explicit `addDependency` call. |
| 5 | The replication rule has a `Filter` but no `DeleteMarkerReplication`. | Same section | Add `DeleteMarkerReplication`. |

Issues 4 and 5 apply only when replication is on. To avoid them, deploy with
`-c enableCrossRegionReplication=false`.

### Backup limitations

- **Only 10 objects are copied per run.** The rest are skipped, and the run
  still reports success.
- **Backups share a bucket with their source files**, so losing the bucket
  loses both.
- **The DR bucket is in the same region** as the primary, so it does not protect
  against a regional outage. That would need a second stack in another region.
- **Archived source files cannot be copied.** Once a file in `daily/` or
  `weekly/` reaches Glacier (90 days by default), any run that tries to copy it
  fails.
- **Validation checks nothing.** It looks in a new, empty folder instead of an
  existing backup.

### Monitoring limitations

- **The backup failure and duration alarms do not work.** They watch metrics
  without the `BackupType` dimension that the Lambda always adds. The failure
  alarm therefore stays in alarm, and the duration alarm never fires.
- **Alarm notifications are not delivered.** The SNS topic uses the
  AWS-managed `aws/sns` key, which CloudWatch alarms cannot use. A
  customer-managed key is needed. Messages sent by the Lambda are unaffected.
- **The Lambda error alarm misses most backup failures**, because the Lambda
  catches errors and returns a status of 500 instead of failing.
- **The "Recent Backup Errors" dashboard panel stays empty.** The Lambda logs to
  its default log group, `/aws/lambda/<function name>`, not the one created here.

### Maintenance

- The Lambdas use Python 3.9, which AWS has deprecated. Move to a supported version.
- There are no automated tests.

## Project layout

```
backup-strategy-cdk/
├── pom.xml                          Maven build and dependency versions
├── cdk.json                         Tells the CDK CLI how to run the app
└── src/main/
    ├── java/com/example/backup/
    │   ├── BackupStrategyApp.java   Entry point; reads the -c options
    │   └── BackupStrategyStack.java All AWS resources, defaults, and validation
    └── resources/lambda/
        ├── backup-orchestrator/     The backup Lambda
        └── random-id/               Generates the bucket name suffix
```

## Differences from the CloudFormation template

Useful if you know the original template:

| CloudFormation | This project |
|---|---|
| Parameters, set at deploy time | `-c` options, set when the template is generated |
| Conditions | Java `if` statements |
| Random ID resource that signals with `cfnresponse` | CDK's `Provider` framework handles the signaling |
| Separate resources redefining the backup bucket to add tiering and replication | Both configured directly on the one bucket |
| Hand-written EventBridge permissions | Added automatically by `Rule.addTarget` |
| Tags repeated on each resource | Applied once to the whole stack |
