# S3 Automated Archive

An AWS CDK (v2) app, written in Java, that sets up scheduled S3 backups. A
Lambda function copies files from a source bucket to a backup bucket every day
and every week, S3 moves the backups to cheaper storage as they age, and
CloudWatch and SNS report on the results. Backups are also replicated to a
second region by default.

It is a port of an existing CloudFormation template, which is not included in
this repository.

> [!NOTE]
> This project is tested against a simulated S3 and its templates pass
> `cfn-lint`, but it **has not been deployed to AWS yet**. Try it with
> `environment=dev`, including a [restore](#restoring-files), before relying on it.

## Contents

- [How it works](#how-it-works)
- [What gets created](#what-gets-created)
- [Getting started](#getting-started)
- [Configuration](#configuration)
- [Running a backup manually](#running-a-backup-manually)
- [Restoring files](#restoring-files)
- [Removing the stacks](#removing-the-stacks)
- [Limitations](#limitations)
- [Running the tests](#running-the-tests)
- [Project layout](#project-layout)
- [Differences from the CloudFormation template](#differences-from-the-cloudformation-template)

## How it works

```mermaid
flowchart LR
    S[("Source bucket")] --> L["Backup Lambda"]
    EB["EventBridge<br/>daily + weekly"] -->|starts| L
    L -->|copies| B[("Backup bucket")]
    B -->|"replication<br/>(optional)"| DR[("DR bucket<br/>second region")]
    L -->|metrics| CW["CloudWatch<br/>alarms + dashboard"]
    L -->|result| SNS["SNS topic<br/>optional email"]
    CW -->|alerts| SNS
```

1. **You upload files** to the source bucket under `daily/` or `weekly/`.
   Nothing in this project puts them there for you.
2. **EventBridge starts the Lambda** on a schedule:

   | Schedule | Default time (UTC) | Copies from | What is copied |
   |---|---|---|---|
   | Daily | 02:00 every day | `daily/` | `incremental`: files that are new or changed since the last daily run |
   | Weekly | 01:00 every Sunday | `weekly/` | `full`: every file |

3. **The Lambda copies the files** to the backup bucket, under
   `backups/<type>/<timestamp>/<original key>`. It also writes a manifest: a
   list of every file and where its current backup is.
4. **It reports the result** as CloudWatch metrics and an SNS message.
5. **S3 moves backups to cheaper storage** as they age:

   | Backup age | Storage class |
   |---|---|
   | 0 days | Standard |
   | 30 days | Standard-IA |
   | 90 days | Glacier |
   | 365 days | Deep Archive |

   Backups never expire. Overwritten or deleted versions are removed after 2,555
   days (about 7 years). Files in the source bucket are never archived; their
   old versions are removed after 30 days.

## What gets created

| Resource | Purpose |
|---|---|
| Source bucket | Holds the files to back up. |
| Backup bucket | Holds the backups. The Lambda can add to it but not delete from it. |
| DR bucket (optional, on by default) | Receives a replica of the backups, in a second region. |
| Access-log bucket | Stores the source and backup buckets' access logs for 90 days. |
| Backup Lambda (Python) | Runs the backups. |
| Two EventBridge rules | Start the daily and weekly backups. |
| SNS topic | Sends notifications, by email if you provide an address. |
| Five CloudWatch alarms | Backup failure, backup duration, Lambda errors, Lambda throttles, and Standard storage above 100 GB. |
| CloudWatch dashboard | Backup results, storage by class, and Lambda performance. |
| Log group | The Lambda's logs, encrypted and kept for 30 days. |
| Two KMS keys | Encrypt the logs and the notifications. |

All buckets are encrypted and block public access. All except the access-log
bucket keep old versions of files.

The DR bucket is in its own stack, `BackupStrategyDRStack`, because a stack can
only create resources in one region. Everything else is in `BackupStrategyStack`,
which also creates the supporting IAM roles and a small helper Lambda that
generates a random suffix, so that bucket names are unique.

## Getting started

### Prerequisites

- Java 11 or later, and Maven
- Node.js and the AWS CDK CLI: `npm install -g aws-cdk`
- AWS credentials for the target account
- Both regions bootstrapped for CDK, once per account. Use your own account ID
  and regions; the second is the DR region:

  ```bash
  cdk bootstrap aws://123456789012/us-east-1 aws://123456789012/us-west-2
  ```

### Deploy

Run these from the `backup-strategy-cdk` directory:

```bash
cd backup-strategy-cdk
cdk synth     # build and generate the CloudFormation templates
cdk deploy --all \
  -c projectName=my-backups \
  -c environment=prod \
  -c notificationEmail=ops@example.com
```

The DR region is `us-west-2` by default and must differ from your main region. If
you deploy to `us-west-2`, choose another with `-c disasterRecoveryRegion=...`, or
turn replication off with `-c enableCrossRegionReplication=false`.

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
| `projectName` | `backup-strategy` | Lowercase letters, numbers, hyphens. With replication on, about 24 characters at most, depending on the environment and DR region. |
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
| `transitionToIADays` | `30` | 30–365 |
| `transitionToGlacierDays` | `90` | 30–730 |
| `transitionToDeepArchiveDays` | `365` | 90–3650 |
| `retainObjectsAfterDeletionDays` | `2555` | 365–10000. Days to keep old or deleted versions. |
| `enableIntelligentTiering` | `true` | `true`, `false`. Affects only `intelligent-tier/`, which the Lambda never writes to. |

**Lambda**

| Option | Default | Allowed values |
|---|---|---|
| `lambdaTimeoutSeconds` | `900` | 60–900 |
| `lambdaMemorySizeMb` | `256` | 128–3008 |

**Disaster recovery**

| Option | Default | Allowed values |
|---|---|---|
| `enableCrossRegionReplication` | `true` | `true`, `false` |
| `disasterRecoveryRegion` | `us-west-2` | `us-east-1`, `us-east-2`, `us-west-1`, `us-west-2`, `eu-west-1`, `eu-central-1`, `ap-southeast-1`, `ap-northeast-1` |

## Running a backup manually

The Lambda is named `<projectName>-backup-orchestrator-<environment>`. This
example does a dry run, which counts the files to copy but changes nothing,
sends no notification, and records no metrics:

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
| `source_prefix` | `data/` for backups, everything for checks | Folder to back up or check |
| `dry_run` | `false` | For backups: count files without copying them |

| Backup type | What it does |
|---|---|
| `incremental` | Copies files that are new or changed since the last incremental backup of that folder. |
| `full` | Copies every file. |
| `validation` | Checks that every file in the latest backups exists and is unchanged. |
| `restore_test` | Reads up to 5 of the smallest backed-up files in full and verifies their contents. Skips archived files. |

Checks run only when you start them. A failed run of any type raises an error,
which sets off the alarms.

For anything but a short run, add `--invocation-type Event` so that the command
does not wait for the Lambda. The result arrives by SNS and in the logs.

## Restoring files

The latest manifest for each folder lists every file and its backup:

```bash
aws s3 cp s3://<backup bucket>/backups/manifests/incremental/daily/latest.json .
```

Find the original key under `objects`, then copy its `backup_key` to wherever you
need it:

```bash
aws s3 cp "s3://<backup bucket>/<backup_key>" ./restored-file
```

- **To go back to an earlier backup**, use the `manifest.json` in that run's
  folder, `backups/<type>/<timestamp>/`.
- **Backups in Glacier or Deep Archive** must be restored with
  `aws s3api restore-object` first, which can take hours.
- **If the main region is unavailable**, use the same keys in the DR bucket.

## Removing the stacks

```bash
cdk destroy --all
```

To protect your data, **the buckets, log group, and its KMS key are kept** and
continue to incur charges until you delete them yourself. The log group and the
DR bucket have fixed names, so remove them before redeploying with the same
settings.

## Limitations

- **A run must finish within 15 minutes**, the longest Lambda allows. A run that
  is about to run out of time stops and reports a failure. The next incremental
  run continues where it stopped, but a full backup starts again, so a very
  large `weekly/` folder needs a different approach.
- **One deployment per account and region.** The stack names are fixed, so
  deploying `prod` over `dev` changes the existing stacks instead of adding new
  ones. Use a separate AWS account or region for each environment.
- **Failed runs are not retried automatically.** The next scheduled run tries again.
- **The alarms detect failed runs, not missing ones.** If a schedule is turned
  off, nothing alerts you.
- **Deleting a backup does not delete its DR copy.** This is deliberate.

## Running the tests

From the `backup-strategy-cdk` directory:

```bash
mvn test
```

```bash
pip install -r src/test/python/requirements.txt
```

```bash
python -m unittest discover -s src/test/python
```

The first command tests the stacks. The others test the backup Lambda against a
simulated S3. None of them need an AWS account.

## Project layout

```
backup-strategy-cdk/
├── pom.xml                          Maven build and dependency versions
├── cdk.json                         Tells the CDK CLI how to run the app
└── src/
    ├── main/java/com/example/backup/
    │   ├── BackupStrategyApp.java     Entry point; reads the -c options
    │   ├── BackupStrategyStack.java   Main stack, defaults, and validation
    │   └── DisasterRecoveryStack.java DR bucket
    ├── main/resources/lambda/
    │   ├── backup-orchestrator/       The backup Lambda
    │   └── random-id/                 Generates the bucket name suffix
    └── test/                          Java and Python tests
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
| Source files and backups share one bucket | Separate buckets |
| DR bucket in the same region | DR bucket in a second region, in its own stack |
