variable "expected_account_id" {
  type = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.expected_account_id))
    error_message = "Supply the approved QA account ID."
  }
}

variable "owner" {
  type = string
  validation {
    condition     = length(trimspace(var.owner)) > 0
    error_message = "Supply an accountable owner tag."
  }
}

variable "attachment" {
  description = "Reviewed references from the accepted runtime-ec2 future_messaging_attachment output."
  type = object({
    vpc_id                 = string
    private_route_table_id = string
    private_subnet_ids     = map(string)
    studies_security_group = string
  })
  validation {
    condition     = length(var.attachment.private_subnet_ids) == 2 && length(distinct(values(var.attachment.private_subnet_ids))) == 2
    error_message = "Supply the two distinct existing application subnets keyed by availability zone."
  }
}

variable "third_subnet" {
  description = "Approved nonoverlapping private IPv4 CIDR in a third us-east-1 availability zone."
  type = object({
    availability_zone = string
    cidr              = string
  })
  validation {
    condition = (
      can(regex("^us-east-1[a-z]$", var.third_subnet.availability_zone)) &&
      can(cidrnetmask(var.third_subnet.cidr)) &&
      !contains(keys(var.attachment.private_subnet_ids), var.third_subnet.availability_zone)
    )
    error_message = "The broker subnet needs an approved IPv4 CIDR and a third availability zone."
  }
}

variable "data_key_arn" {
  type = string
  validation {
    condition     = can(regex("^arn:aws:kms:us-east-1:${var.expected_account_id}:key/[a-f0-9-]{36}$", var.data_key_arn))
    error_message = "Use the approved us-east-1 KMS key in the QA account."
  }
}

variable "broker_ami" {
  description = "Reviewed immutable Linux x86_64 AMI with Docker, SSM and AWS CLI. Broker services are installed in a subsequent phase."
  type = object({
    id       = string
    owner_id = string
  })
  validation {
    condition     = can(regex("^ami-[a-f0-9]{17}$", var.broker_ami.id)) && can(regex("^[0-9]{12}$", var.broker_ami.owner_id))
    error_message = "Pin the exact reviewed AMI and its publisher account."
  }
}
