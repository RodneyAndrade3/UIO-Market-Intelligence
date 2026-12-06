variable "automation" {
  default = null
  type = object({
    execution_role_arn = string
    task_role_arn      = optional(string)
    images             = map(string)
    secrets            = map(map(string))
  })
  description = "Immutable QA image digests and Secrets Manager references, never secret values."
  validation {
    condition = var.automation == null ? true : toset(keys(var.automation.images)) == toset(["n8n", "automation-adapter"]) && alltrue([
      for name, digest in var.automation.images : can(regex("^sha256:[0-9a-f]{64}$", digest))
      ]) && toset(keys(var.automation.secrets)) == toset(["n8n", "automation-adapter"]) && alltrue(flatten([
        for entries in values(var.automation.secrets) : [for arn in values(entries) : startswith(arn, "arn:aws:secretsmanager:us-east-1:${var.expected_account_id}:secret:uio/qa/")]
      ])) && startswith(var.automation.execution_role_arn, format("arn:aws:iam::%s:role/", var.expected_account_id)) && (
      var.automation.task_role_arn == null
      ? var.automation.execution_role_arn == format("arn:aws:iam::%s:role/LabRole", var.expected_account_id)
      : startswith(var.automation.task_role_arn, format("arn:aws:iam::%s:role/", var.expected_account_id)) && var.automation.execution_role_arn != var.automation.task_role_arn
    )
    error_message = "Supply approved roles, QA secrets and immutable digests. Academy LabRole can be used only as the execution role, with no task role."
  }
  validation {
    condition = var.automation == null ? true : alltrue(flatten([for owner, entries in var.automation.secrets : [for key, arn in entries :
      startswith(arn, "arn:aws:secretsmanager:us-east-1:${var.expected_account_id}:secret:uio/qa/${key == "AUTOMATION_TOKEN" ? "automation-shared" : owner}-")
    ]]))
    error_message = "Only AUTOMATION_TOKEN may reference the shared automation bundle; every other secret must belong to its container owner."
  }
  validation {
    condition = var.automation == null ? true : alltrue(flatten([for owner, entries in var.automation.secrets : [for key, arn in entries :
      can(regex("^arn:aws:secretsmanager:us-east-1:${var.expected_account_id}:secret:uio/qa/[A-Za-z0-9/_+=.@-]+:${key}::[A-Za-z0-9-]{32,64}$", arn))
    ]]))
    error_message = "Pin each owner JSON field to its exact environment key and immutable secret version ID; moving AWSCURRENT references are not a release contract."
  }
}

variable "automation_desired_count" {
  description = "Keep automation inactive by default. Start exactly one approved consumer after bootstrap."
  type        = number
  default     = 0
  validation {
    condition     = contains([0, 1], var.automation_desired_count) && (var.automation_desired_count == 0 || (var.automation != null && var.automation_accounts_security_group_id != null))
    error_message = "Activation needs one approved release and the private MS-01 callback route."
  }
}

resource "aws_ecs_cluster" "automation" {
  count = var.automation == null ? 0 : 1
  name  = "uio-qa-ec2-messaging-automation"
  tags  = { Service = "automation" }
}

resource "aws_ecs_task_definition" "automation" {
  count                    = var.automation == null ? 0 : 1
  family                   = "uio-qa-ec2-messaging-automation"
  network_mode             = "awsvpc"
  requires_compatibilities = ["FARGATE"]
  cpu                      = "1024"
  memory                   = "2048"
  execution_role_arn       = var.automation.execution_role_arn
  task_role_arn            = var.automation.task_role_arn
  container_definitions = jsonencode([for name, digest in var.automation.images : merge({
    name = name, essential = true
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group = aws_cloudwatch_log_group.automation[0].name, awslogs-region = "us-east-1", awslogs-stream-prefix = name
      }
    }
    image = "${var.expected_account_id}.dkr.ecr.us-east-1.amazonaws.com/uio/qa/${name}@${digest}"
    environment = concat([{ name = "UIO_ENVIRONMENT", value = "qa" }], name == "n8n" ? [
      { name = "DB_TYPE", value = "postgresdb" },
      { name = "AUTOMATION_URL", value = "http://127.0.0.1:8090" },
      { name = "N8N_BLOCK_ENV_ACCESS_IN_NODE", value = "false" },
      { name = "N8N_DIAGNOSTICS_ENABLED", value = "false" },
      { name = "N8N_LISTEN_ADDRESS", value = "127.0.0.1" },
      { name = "DB_POSTGRESDB_SSL_ENABLED", value = "true" },
      { name = "DB_POSTGRESDB_SSL_REJECT_UNAUTHORIZED", value = "true" },
      { name = "DB_POSTGRESDB_HOST", value = aws_db_instance.automation.address },
      { name = "UIO_N8N_MESSAGING_PROFILE", value = "mtls-external" },
      { name = "UIO_N8N_RABBITMQ_HOST", value = aws_route53_record.broker["rabbitmq-0"].fqdn },
      { name = "UIO_N8N_RABBITMQ_PORT", value = "5671" },
      { name = "UIO_N8N_RABBITMQ_VHOST", value = "uio-qa" },
    ] : [{ name = "CALLBACK_URL", value = "https://accounts-access.uio-qa.internal:8080/api/v1/notification-outcomes" }])
    secrets = [for key, arn in var.automation.secrets[name] : { name = key, valueFrom = arn }]
  }, name == "n8n" ? { entryPoint = ["tini", "--", "node", "/opt/uio/qa/messaging.cjs"], command = ["start"] } : {})])
  lifecycle {
    precondition {
      condition     = toset(keys(var.automation.secrets["n8n"])) == toset(["DB_POSTGRESDB_DATABASE", "DB_POSTGRESDB_USER", "DB_POSTGRESDB_PASSWORD", "DB_POSTGRESDB_SSL_CA", "N8N_ENCRYPTION_KEY", "AUTOMATION_TOKEN", "UIO_N8N_RABBITMQ_CA", "UIO_N8N_RABBITMQ_CLIENT_CERT", "UIO_N8N_RABBITMQ_CLIENT_KEY", "UIO_N8N_RABBITMQ_KEY_PASSPHRASE"]) && toset(keys(var.automation.secrets["automation-adapter"])) == toset(["AUTOMATION_DB_URL", "AUTOMATION_TOKEN", "UIO_NOTIFICATION_CALLBACK_SECRET", "AUTOMATION_DB_TLS_CA", "UIO_CALLBACK_TLS_CA"]) && lookup(var.automation.secrets["n8n"], "AUTOMATION_TOKEN", "") == lookup(var.automation.secrets["automation-adapter"], "AUTOMATION_TOKEN", "missing")
      error_message = "Reference the durable n8n and adapter database, TLS, encryption and callback configuration."
    }
  }
}
resource "aws_ecs_service" "automation" {
  count            = var.automation == null ? 0 : 1
  name             = "messaging-automation"
  cluster          = aws_ecs_cluster.automation[0].id
  task_definition  = aws_ecs_task_definition.automation[0].arn
  launch_type      = "FARGATE"
  platform_version = "1.4.0"
  # Activation follows broker, database, private routing and restoration checks.
  desired_count                      = var.automation_desired_count
  deployment_minimum_healthy_percent = 0
  deployment_maximum_percent         = 100
  network_configuration {
    subnets          = sort(values(var.attachment.private_subnet_ids))
    security_groups  = [aws_security_group.messaging["automation"].id]
    assign_public_ip = false
  }
  tags = { Service = "automation" }
}

resource "aws_cloudwatch_log_group" "automation" {
  count             = var.automation == null && !local.prepare_automation_assets ? 0 : 1
  name              = "/uio/qa/messaging-ec2/automation"
  retention_in_days = 14
  tags              = { Service = "automation" }
}
