locals {
  owners = toset(["accounts-access", "studies"])
  key_policy = {
    Version = "2012-10-17"
    Statement = [
      { Sid = "EnableOwnedIAM", Effect = "Allow", Principal = { AWS = "arn:aws:iam::${var.expected_account_id}:root" }, Action = "kms:*", Resource = "*" },
      { Sid = "ApprovedOperator", Effect = "Allow", Principal = { AWS = var.operator_role_arn }, Action = "kms:*", Resource = "*" }
    ]
  }
}
resource "aws_kms_key" "state" {
  description             = "UIO QA Terraform state only"
  enable_key_rotation     = true
  deletion_window_in_days = 30
  policy                  = jsonencode(local.key_policy)
  tags                    = { Service = "terraform-state" }
  lifecycle { prevent_destroy = true }
}
resource "aws_kms_alias" "state" {
  name          = "alias/uio-qa-state"
  target_key_id = aws_kms_key.state.key_id
  lifecycle { prevent_destroy = true }
}
resource "aws_kms_key" "data" {
  description             = "UIO QA retained artifacts, owner secrets, logs and data"
  enable_key_rotation     = true
  deletion_window_in_days = 30
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat(local.key_policy.Statement, [{
      Sid    = "OwnedQALogs", Effect = "Allow", Principal = { Service = "logs.us-east-1.amazonaws.com" }
      Action = ["kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:DescribeKey"], Resource = "*"
      Condition = {
        ArnLike      = { "kms:EncryptionContext:aws:logs:arn" = "arn:aws:logs:us-east-1:${var.expected_account_id}:log-group:/uio/qa/*" }
        StringEquals = { "aws:SourceAccount" = var.expected_account_id }
      }
    }])
  })
  lifecycle { prevent_destroy = true }
}
resource "aws_kms_alias" "data" {
  name          = "alias/uio-qa-data"
  target_key_id = aws_kms_key.data.key_id
  lifecycle { prevent_destroy = true }
}
resource "aws_s3_bucket" "state" {
  count         = var.iam_mode == "owned" && var.existing_state_bucket == null ? 1 : 0
  bucket_prefix = "uio-qa-tfstate-"
  force_destroy = false
  tags          = { Service = "terraform-state" }
  lifecycle { prevent_destroy = true }
}
data "aws_s3_bucket" "state" {
  count  = var.existing_state_bucket == null ? 0 : 1
  bucket = var.existing_state_bucket
  lifecycle {
    postcondition {
      condition     = self.bucket_region == "us-east-1"
      error_message = "The existing state bucket must remain in the approved region."
    }
  }
}
locals {
  state_bucket = one(concat(aws_s3_bucket.state[*].id, data.aws_s3_bucket.state[*].id))
  state_arn    = "arn:aws:s3:::${local.state_bucket}"
}
resource "aws_s3_bucket_versioning" "state" {
  bucket = local.state_bucket
  versioning_configuration { status = "Enabled" }
  lifecycle { prevent_destroy = true }
}
resource "aws_s3_bucket_public_access_block" "state" {
  bucket                  = local.state_bucket
  block_public_acls       = true
  ignore_public_acls      = true
  block_public_policy     = true
  restrict_public_buckets = true
  lifecycle { prevent_destroy = true }
}
resource "aws_s3_bucket_server_side_encryption_configuration" "state" {
  bucket = local.state_bucket
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = aws_kms_key.state.arn
    }
    bucket_key_enabled = true
  }
  lifecycle { prevent_destroy = true }
}
resource "aws_s3_bucket_policy" "state" {
  bucket = local.state_bucket
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "RequireTLS", Effect = "Deny", Principal = "*", Action = "s3:*"
      Resource  = [local.state_arn, "${local.state_arn}/*"]
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
    }]
  })
  lifecycle { prevent_destroy = true }
}
# Metadata slots only. Private values are never handled by Terraform.
resource "aws_secretsmanager_secret" "owner" {
  for_each                = local.owners
  name                    = "uio/qa/${each.key}-application"
  kms_key_id              = aws_kms_key.data.arn
  recovery_window_in_days = 30
  tags                    = { Service = each.key }
  lifecycle { prevent_destroy = true }
}
