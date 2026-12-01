terraform {
  required_version = ">= 1.14.0, < 1.18.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.40.0"
    }
  }
  # Initial bootstrap cannot depend on an S3 bucket that does not exist yet.
  # Its owner keeps this local state/plan protected and independently backed up.
  backend "local" {}
}
variable "expected_account_id" {
  type = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.expected_account_id))
    error_message = "Supply the approved QA account privately."
  }
}
variable "operator_role_arn" {
  type = string
  validation {
    condition     = startswith(var.operator_role_arn, "arn:aws:iam::${var.expected_account_id}:role/")
    error_message = "The bootstrap operator must be an approved role in this QA account."
  }
}
variable "owner" {
  type = string
  validation {
    condition     = length(trimspace(var.owner)) > 0
    error_message = "Supply the approved owner tag."
  }
}
provider "aws" {
  profile             = "default"
  region              = "us-east-1"
  allowed_account_ids = [var.expected_account_id]
  default_tags {
    tags = {
      Project   = "UIO-Market-Intelligence", Environment = "qa", Service = "bootstrap"
      ManagedBy = "Terraform", Owner = var.owner
    }
  }
}
