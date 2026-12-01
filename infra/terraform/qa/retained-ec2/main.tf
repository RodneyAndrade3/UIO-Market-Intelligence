variable "data_key_arn" {
  type = string
  validation {
    condition     = startswith(var.data_key_arn, "arn:aws:kms:us-east-1:${var.expected_account_id}:key/")
    error_message = "Use the existing approved QA data key."
  }
}
variable "recovery_bucket" {
  type        = string
  description = "Dedicated externally held recovery bucket; verify account, region and ownership tags before planning."
  validation {
    condition     = can(regex("^uio-qa-recovery-[a-z0-9-]+$", var.recovery_bucket))
    error_message = "Supply the dedicated QA recovery bucket, never a practice/state bucket."
  }
}
data "aws_s3_bucket" "recovery" {
  bucket = var.recovery_bucket
  lifecycle {
    postcondition {
      condition     = self.bucket_region == "us-east-1"
      error_message = "The QA recovery bucket must remain in the approved region."
    }
  }
}
resource "terraform_data" "recovery_custody" {
  input = var.recovery_bucket
  lifecycle {
    ignore_changes  = [input]
    prevent_destroy = true
    postcondition {
      condition     = self.output == var.recovery_bucket
      error_message = "Preserve the original recovery bucket; do not rebind retained state."
    }
  }
}
resource "aws_ecr_repository" "image" {
  for_each             = toset(["accounts-access", "studies"])
  name                 = "uio/qa/${each.key}"
  image_tag_mutability = "IMMUTABLE"
  force_delete         = false
  encryption_configuration {
    encryption_type = "KMS"
    kms_key         = var.data_key_arn
  }
  image_scanning_configuration { scan_on_push = true }
  tags = { Service = each.key }
  lifecycle { prevent_destroy = true }
}
resource "aws_cloudwatch_log_group" "session" {
  for_each          = toset(["accounts-access", "studies"])
  name              = "/uio/qa/${each.key}"
  kms_key_id        = var.data_key_arn
  retention_in_days = 7
  tags              = { Service = each.key }
  lifecycle { prevent_destroy = true }
}
resource "aws_s3_bucket_public_access_block" "recovery" {
  bucket                  = data.aws_s3_bucket.recovery.id
  block_public_acls       = true
  ignore_public_acls      = true
  block_public_policy     = true
  restrict_public_buckets = true
  lifecycle { prevent_destroy = true }
}
resource "aws_s3_bucket_versioning" "recovery" {
  bucket = data.aws_s3_bucket.recovery.id
  versioning_configuration { status = "Enabled" }
  lifecycle { prevent_destroy = true }
}
resource "aws_s3_bucket_server_side_encryption_configuration" "recovery" {
  bucket = data.aws_s3_bucket.recovery.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = var.data_key_arn
    }
    bucket_key_enabled = true
  }
  lifecycle { prevent_destroy = true }
}
resource "aws_s3_bucket_policy" "transport" {
  bucket = data.aws_s3_bucket.recovery.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "RequireTLS", Effect = "Deny", Principal = "*", Action = "s3:*"
      Resource  = [data.aws_s3_bucket.recovery.arn, "${data.aws_s3_bucket.recovery.arn}/*"]
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
    }]
  })
  lifecycle { prevent_destroy = true }
}
output "recovery_custody" {
  value = { bucket = data.aws_s3_bucket.recovery.id, lifecycle = "external-preserved", protections = "terraform-managed" }
}
