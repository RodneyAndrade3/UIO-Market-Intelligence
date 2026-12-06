variable "automation_accounts_security_group_id" {
  description = "Existing private QA MS-01 group. Supplying it prepares stopped automation dependencies."
  type        = string
  default     = null
  validation {
    condition     = var.automation_accounts_security_group_id == null ? true : can(regex("^sg-[a-f0-9]+$", var.automation_accounts_security_group_id))
    error_message = "Supply the existing QA MS-01 security group ID."
  }
}

locals {
  prepare_automation_assets = var.automation_accounts_security_group_id != null
}

data "aws_security_group" "automation_accounts" {
  count = local.prepare_automation_assets ? 1 : 0
  id    = var.automation_accounts_security_group_id
  lifecycle {
    postcondition {
      condition = (self.vpc_id == data.aws_vpc.qa.id && lookup(self.tags, "Project", "") == "UIO-Market-Intelligence" &&
      lookup(self.tags, "Environment", "") == "qa" && lookup(self.tags, "Service", "") == "accounts-access")
      error_message = "The callback destination must be MS-01 in the same private QA VPC."
    }
  }
}

resource "aws_vpc_security_group_egress_rule" "automation_callback" {
  count                        = local.prepare_automation_assets ? 1 : 0
  security_group_id            = aws_security_group.messaging["automation"].id
  referenced_security_group_id = data.aws_security_group.automation_accounts[0].id
  ip_protocol                  = "tcp"
  from_port                    = 8080
  to_port                      = 8080
}

resource "aws_vpc_security_group_ingress_rule" "automation_callback" {
  count                        = local.prepare_automation_assets ? 1 : 0
  security_group_id            = data.aws_security_group.automation_accounts[0].id
  referenced_security_group_id = aws_security_group.messaging["automation"].id
  ip_protocol                  = "tcp"
  from_port                    = 8080
  to_port                      = 8080
}

resource "aws_ecr_repository" "automation_image" {
  for_each             = local.prepare_automation_assets ? toset(["n8n", "automation-adapter"]) : toset([])
  name                 = format("uio/qa/%s", each.key)
  image_tag_mutability = "IMMUTABLE"
  force_delete         = false
  image_scanning_configuration { scan_on_push = true }
  encryption_configuration {
    encryption_type = "KMS"
    kms_key         = var.data_key_arn
  }
  tags = { Service = each.key }
  lifecycle { prevent_destroy = true }
}

resource "aws_secretsmanager_secret" "automation_bundle" {
  for_each                = local.prepare_automation_assets ? toset(["n8n", "automation-adapter", "automation-shared"]) : toset([])
  name                    = format("uio/qa/%s-runtime", each.key)
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = 7
  tags                    = { Service = each.key }
  lifecycle { prevent_destroy = true }
}

output "automation_asset_references" {
  value = {
    ecr_repositories = { for owner, repository in aws_ecr_repository.automation_image : owner => repository.repository_url }
    secret_arns      = { for owner, secret in aws_secretsmanager_secret.automation_bundle : owner => secret.arn }
  }
}
