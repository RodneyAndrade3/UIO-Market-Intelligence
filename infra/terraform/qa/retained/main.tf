# State storage and its KMS key are provisioned independently by the state owner.
variable "data_key_arn" {
  type = string
  validation {
    condition     = startswith(var.data_key_arn, "arn:aws:kms:us-east-1:${var.expected_account_id}:key/")
    error_message = "Use a reviewed QA key in the expected region and account."
  }
}

resource "aws_ecr_repository" "image" {
  for_each             = toset(concat(["accounts-access", "studies"], var.qa_stage == "full" ? ["automation-adapter", "n8n"] : []))
  name                 = "uio/qa/${each.key}"
  image_tag_mutability = "IMMUTABLE"
  force_delete         = false
  encryption_configuration {
    encryption_type = "KMS"
    kms_key         = var.data_key_arn
  }
  image_scanning_configuration {
    scan_on_push = true
  }
  tags = { Service = each.key }
  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_s3_bucket" "recovery" {
  bucket_prefix = "uio-qa-recovery-"
  force_destroy = false
  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_s3_bucket_public_access_block" "recovery" {
  bucket                  = aws_s3_bucket.recovery.id
  block_public_acls       = true
  ignore_public_acls      = true
  block_public_policy     = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_versioning" "recovery" {
  bucket = aws_s3_bucket.recovery.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "recovery" {
  bucket = aws_s3_bucket.recovery.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = var.data_key_arn
    }
    bucket_key_enabled = true
  }
}

resource "aws_s3_bucket_policy" "transport" {
  bucket = aws_s3_bucket.recovery.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "RequireTLS", Effect = "Deny", Principal = "*", Action = "s3:*"
      Resource  = [aws_s3_bucket.recovery.arn, "${aws_s3_bucket.recovery.arn}/*"]
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
    }]
  })
}
