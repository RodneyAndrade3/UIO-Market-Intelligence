terraform {
  required_version = ">= 1.14.0, < 1.18.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.40.0"
    }
  }

}

provider "aws" {
  region              = "us-east-1"
  allowed_account_ids = [var.expected_account_id]

  default_tags {
    tags = {
      Project     = "UIO-Market-Intelligence"
      Environment = "main"
      Component   = "state"
      ManagedBy   = "Terraform"
    }
  }
}


variable "expected_account_id" {
  description = "The independently approved full account ID of the second Learner Lab."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.expected_account_id)) && !endswith(var.expected_account_id, "4171")
    error_message = "Supply the second Learner Lab account ID. Accounts ending in 4171 are reserved for QA."
  }
}

resource "aws_kms_key" "state" {
  description             = "UIO Learner Lab main state"
  enable_key_rotation     = true
  deletion_window_in_days = 30
  lifecycle { prevent_destroy = true }
}

resource "aws_kms_alias" "state" {
  name          = "alias/uio-main-tfstate"
  target_key_id = aws_kms_key.state.key_id
}

module "state" {
  source      = "../../modules/demo-private-bucket"
  bucket_name = "uio-main-${var.expected_account_id}-tfstate"
  kms_key_arn = aws_kms_key.state.arn
}

output "backend_config" {
  description = "Pass these settings via a private .tfbackend file after confirming STS."
  value = {
    bucket              = module.state.name
    kms_key_id          = aws_kms_key.state.arn
    allowed_account_ids = [var.expected_account_id]
  }
}
