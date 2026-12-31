locals {
  bucket = "uio-qa-${var.expected_account_id}-web-nginx"
  arn    = "arn:aws:s3:::${local.bucket}"
  required_tags = {
    Project     = "UIO-Market-Intelligence"
    Environment = "qa"
    Component   = "web-nginx"
    ManagedBy   = "external"
    Owner       = var.owner
  }
}

data "aws_caller_identity" "current" {
  lifecycle {
    postcondition {
      condition     = self.account_id == var.expected_account_id
      error_message = "Use the approved QA session."
    }
  }
}

# GetResources returns resources owned by the caller's account in this region.
# The bucket data source in AWS 6.40 does not expose tags.
data "aws_resourcegroupstaggingapi_resources" "web" {
  resource_arn_list = [local.arn]
  lifecycle {
    postcondition {
      condition = length(self.resource_tag_mapping_list) == 1 && alltrue([
        for item in self.resource_tag_mapping_list : item.resource_arn == local.arn && alltrue([
          for key, value in local.required_tags : lookup(item.tags, key, null) == value
        ])
      ])
      error_message = "Require the dedicated account-owned QA web bucket and all approved external ownership tags."
    }
  }
}

data "aws_s3_bucket" "web" {
  bucket = local.bucket
  lifecycle {
    postcondition {
      condition     = self.bucket_region == "us-east-1" && self.arn == local.arn
      error_message = "The external QA web bucket must match its approved ARN and region."
    }
  }
}

resource "aws_s3_bucket_public_access_block" "web" {
  bucket                  = data.aws_s3_bucket.web.bucket
  block_public_acls       = true
  ignore_public_acls      = true
  block_public_policy     = true
  restrict_public_buckets = true
  depends_on              = [data.aws_caller_identity.current, data.aws_resourcegroupstaggingapi_resources.web]
  lifecycle { prevent_destroy = true }
}

resource "aws_s3_bucket_policy" "web" {
  bucket = aws_s3_bucket_public_access_block.web.bucket
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "DenyInsecureTransport"
      Effect    = "Deny"
      Principal = "*"
      Action    = "s3:*"
      Resource  = [local.arn, "${local.arn}/*"]
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
    }]
  })
  lifecycle { prevent_destroy = true }
}

resource "aws_s3_bucket_ownership_controls" "web" {
  bucket = aws_s3_bucket_public_access_block.web.bucket
  rule { object_ownership = "BucketOwnerEnforced" }
  lifecycle { prevent_destroy = true }
}

resource "aws_s3_bucket_versioning" "web" {
  bucket                = aws_s3_bucket_public_access_block.web.bucket
  expected_bucket_owner = var.expected_account_id
  versioning_configuration { status = "Enabled" }
  lifecycle { prevent_destroy = true }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "web" {
  bucket                = aws_s3_bucket_public_access_block.web.bucket
  expected_bucket_owner = var.expected_account_id
  rule {
    apply_server_side_encryption_by_default { sse_algorithm = "AES256" }
  }
  lifecycle { prevent_destroy = true }
}
output "bucket_name" { value = aws_s3_bucket_public_access_block.web.bucket }
