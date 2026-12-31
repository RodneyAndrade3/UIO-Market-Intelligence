terraform {
  required_version = ">= 1.14.0, < 1.18.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.40.0"
    }
  }
  backend "s3" {
    key          = "qa/web-nginx/terraform.tfstate"
    region       = "us-east-1"
    encrypt      = true
    use_lockfile = true
  }
}

variable "expected_account_id" {
  type     = string
  nullable = false
  validation {
    condition     = can(regex("^[0-9]{8}3748$", var.expected_account_id))
    error_message = "Supply the approved QA account ending in 3748."
  }
}
variable "owner" {
  type     = string
  nullable = false
  validation {
    condition     = trimspace(var.owner) != ""
    error_message = "Supply the approved QA owner tag."
  }
}
provider "aws" {
  region              = "us-east-1"
  allowed_account_ids = [var.expected_account_id]
}
