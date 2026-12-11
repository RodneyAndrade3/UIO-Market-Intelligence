terraform {
  required_version = ">= 1.14.0, < 1.18.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.40.0"
    }
  }
  backend "s3" {
    key          = "qa/ec2/expansion/terraform.tfstate"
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
      Environment = "qa"
      Component   = "expansion-ec2"
      ManagedBy   = "Terraform"
      Owner       = var.owner
    }
  }
}

data "aws_caller_identity" "current" {}

resource "terraform_data" "approved_attachment" {
  lifecycle {
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.expected_account_id
      error_message = "The active AWS session must belong to the approved QA account."
    }
    precondition {
      condition     = data.aws_route53_zone.existing.zone_id == var.attachment.private_zone_id
      error_message = "The approved private DNS zone must match the hosted zone attached to the existing QA VPC."
    }
    precondition {
      condition = alltrue([
        for slot, subnet in data.aws_subnet.private :
        subnet.vpc_id == var.attachment.vpc_id && !subnet.map_public_ip_on_launch &&
        subnet.availability_zone == split("/", slot)[1]
      ])
      error_message = "Use the four reviewed private QA subnets in the expected VPC and availability zones."
    }
    precondition {
      condition = alltrue([
        for service, sg in data.aws_security_group.existing :
        sg.vpc_id == var.attachment.vpc_id && lookup(sg.tags, "Service", "") == service
      ])
      error_message = "Use the existing MS-01 and MS-02 owner security groups in the QA VPC."
    }
  }
}
