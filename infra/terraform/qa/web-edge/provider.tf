terraform {
  required_version = ">= 1.14.0, < 1.18.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.40.0"
    }
  }
  backend "s3" {
    key          = "qa/web-edge/terraform.tfstate"
    region       = "us-east-1"
    encrypt      = true
    use_lockfile = true
  }
}

variable "expected_account_id" {
  description = "Independently verified full account ID of the approved QA Learner Lab."
  type        = string
  nullable    = false
  validation {
    condition     = can(regex("^[0-9]{8}3748$", var.expected_account_id))
    error_message = "Supply the full 12-digit QA account ID ending in 3748."
  }
}

variable "owner" {
  description = "Owner tag for the QA web infrastructure."
  type        = string
  nullable    = false
  validation {
    condition     = length(trimspace(var.owner)) > 0
    error_message = "Supply the approved QA owner tag."
  }
}

variable "qa_public_hostname" {
  description = "Approved public MS-01 HTTPS hostname from the accepted runtime-ec2 qa_entry.hostname."
  type        = string
  nullable    = false
  validation {
    condition = (
      length(var.qa_public_hostname) <= 253 &&
      can(regex("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$", var.qa_public_hostname)) &&
      !can(regex("(^|\\.)(internal|local|localdomain|localhost|invalid|test|example|example\\.(com|org|net)|cloudfront\\.net|amazonaws\\.com)$", var.qa_public_hostname))
    )
    error_message = "Use the approved public DNS hostname for MS-01 in lowercase, without a scheme, port or path. Private names, placeholders, raw AWS endpoints and CloudFront hosts are invalid."
  }
}

provider "aws" {
  region              = "us-east-1"
  allowed_account_ids = [var.expected_account_id]
  default_tags {
    tags = {
      Project     = "UIO-Market-Intelligence"
      Environment = "qa"
      Component   = "web-edge"
      ManagedBy   = "Terraform"
      Owner       = var.owner
    }
  }
}

data "aws_caller_identity" "current" {
  lifecycle {
    postcondition {
      condition     = self.account_id == var.expected_account_id
      error_message = "The active AWS session must match the full approved QA account ID."
    }
  }
}
