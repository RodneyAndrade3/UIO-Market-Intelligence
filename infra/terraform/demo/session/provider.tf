terraform {
  required_version = ">= 1.14.0, < 1.18.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.40.0"
    }
  }

  backend "s3" {
    key          = "demo/main/terraform.tfstate"
    region       = "us-east-1"
    encrypt      = true
    use_lockfile = true
  }

}

provider "aws" {
  region              = "us-east-1"
  allowed_account_ids = [var.expected_account_id]

  default_tags {
    tags = {
      Project     = "UIO-Market-Intelligence"
      Environment = "demo"
      Component   = "main-session"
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
