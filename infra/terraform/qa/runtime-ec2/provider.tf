terraform {
  required_version = ">= 1.14.0, < 1.18.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.40.0"
    }
  }
  backend "s3" {
    key          = "qa/ec2/runtime/terraform.tfstate"
    region       = "us-east-1"
    profile      = "default"
    encrypt      = true
    use_lockfile = true
  }
}

variable "expected_account_id" {
  type = string
  validation {
    condition     = can(regex("^[0-9]{8}3748$", var.expected_account_id))
    error_message = "Supply the full approved QA account ending in 3748 privately."
  }
}
variable "environment" {
  type = string
  validation {
    condition     = var.environment == "qa"
    error_message = "This runtime is exclusively for QA."
  }
}
variable "owner" {
  type = string
  validation {
    condition     = length(trimspace(var.owner)) > 0
    error_message = "Supply an approved owner tag."
  }
}
variable "qa_stage" {
  type    = string
  default = "partial"
  validation {
    condition     = var.qa_stage == "partial"
    error_message = "The EC2 runtime currently accepts only the two-service partial stage."
  }
}
resource "terraform_data" "topology" {
  input = "ec2"
  lifecycle {
    ignore_changes = [input]
    postcondition {
      condition     = self.output == "ec2"
      error_message = "Never adopt a Kubernetes runtime into the EC2 state."
    }
  }
}
provider "aws" {
  profile             = "default"
  region              = "us-east-1"
  allowed_account_ids = [var.expected_account_id]
  default_tags {
    tags = {
      Project = "UIO-Market-Intelligence", Environment = var.environment
      Service = "platform", ManagedBy = "Terraform", Owner = var.owner
    }
  }
}
output "qa_stage" { value = var.qa_stage }
output "qa_topology" { value = "ec2" }
