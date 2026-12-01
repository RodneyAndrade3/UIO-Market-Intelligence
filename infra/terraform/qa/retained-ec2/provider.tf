terraform {
  required_version = ">= 1.14.0, < 1.18.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.40.0"
    }
  }
  backend "s3" {
    key          = "qa/ec2/retained/terraform.tfstate"
    region       = "us-east-1"
    profile      = "default"
    encrypt      = true
    use_lockfile = true
  }
}

variable "expected_account_id" {
  type = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.expected_account_id))
    error_message = "Supply the approved QA account privately."
  }
}

variable "environment" {
  type = string
  validation {
    condition     = var.environment == "qa"
    error_message = "This root is exclusively for QA."
  }
}

variable "owner" {
  type = string
  validation {
    condition     = length(trimspace(var.owner)) > 0
    error_message = "Supply an approved owner tag."
  }
}

provider "aws" {
  profile             = "default"
  region              = "us-east-1"
  allowed_account_ids = [var.expected_account_id]
  default_tags {
    tags = {
      Project     = "UIO-Market-Intelligence"
      Environment = var.environment
      Service     = "platform"
      ManagedBy   = "Terraform"
      Owner       = var.owner
    }
  }
}
