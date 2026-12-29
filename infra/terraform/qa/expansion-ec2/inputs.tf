variable "enable_qa_expansion" {
  type        = bool
  default     = false
  nullable    = false
  description = "Explicit local approval for the additive AWS QA infrastructure plan. Setting false rejects the plan."
  validation {
    condition     = var.enable_qa_expansion
    error_message = "Expansion is opt-in. Use the local reviewed QA inputs only after permission to plan."
  }
}

variable "expected_account_id" {
  type        = string
  nullable    = false
  description = "Verified 12-digit account ID for the approved AWS QA Learner Lab, ending in 3748."
  validation {
    condition     = can(regex("^[0-9]{8}3748$", var.expected_account_id))
    error_message = "Supply the full approved QA AWS account ID ending in 3748."
  }
}

variable "owner" {
  type     = string
  nullable = false
  validation {
    condition     = length(trimspace(var.owner)) > 0
    error_message = "Supply the approved QA owner tag."
  }
}

variable "attachment" {
  description = "Reviewed attachment to the accepted private QA runtime, supplied without importing its state."
  type = object({
    vpc_id                     = string
    private_zone_id            = string
    private_domain             = string
    application_subnet_ids     = map(string)
    database_subnet_ids        = map(string)
    service_security_group_ids = map(string)
  })
  nullable = false
  validation {
    condition = (
      can(regex("^vpc-[0-9a-f]{8,17}$", var.attachment.vpc_id)) &&
      can(regex("^Z[A-Z0-9]+$", var.attachment.private_zone_id)) &&
      can(regex("^[a-z0-9-]+(\\.[a-z0-9-]+)*\\.internal$", var.attachment.private_domain)) &&
      toset(keys(var.attachment.application_subnet_ids)) == local.zones &&
      toset(keys(var.attachment.database_subnet_ids)) == local.zones &&
      length(distinct(concat(values(var.attachment.application_subnet_ids), values(var.attachment.database_subnet_ids)))) == 4 &&
      alltrue([for id in concat(values(var.attachment.application_subnet_ids), values(var.attachment.database_subnet_ids)) : can(regex("^subnet-[0-9a-f]{8,17}$", id))]) &&
      toset(keys(var.attachment.service_security_group_ids)) == toset(["accounts-access", "studies"]) &&
      length(distinct(values(var.attachment.service_security_group_ids))) == 2 &&
      alltrue([for id in values(var.attachment.service_security_group_ids) : can(regex("^sg-[0-9a-f]{8,17}$", id))])
    )
    error_message = "Supply disjoint private application/database subnets and the two existing owner groups, with the QA private DNS zone."
  }
}

variable "host_ami" {
  type        = string
  nullable    = false
  description = "Exact Amazon ECS-optimized AL2023 AMI already reviewed for the accepted QA owner hosts."
  validation {
    condition     = can(regex("^ami-[0-9a-f]{17}$", var.host_ami))
    error_message = "Supply the reviewed x86_64 host AMI ID."
  }
}

variable "host_ami_parameter_version" {
  type        = number
  nullable    = false
  description = "Observed version of the public SSM recommendation that must still identify the reviewed AMI at plan time."
  validation {
    condition     = var.host_ami_parameter_version > 0 && floor(var.host_ami_parameter_version) == var.host_ami_parameter_version
    error_message = "Supply the reviewed positive integer SSM parameter version."
  }
}

variable "iam_mode" {
  type     = string
  default  = "owned"
  nullable = false
  validation {
    condition     = contains(["owned", "academy"], var.iam_mode)
    error_message = "Use approved scoped owner identities or explicit Academy LabRole mode."
  }
}

variable "instance_profiles" {
  type     = map(string)
  nullable = false
  validation {
    condition = (
      toset(keys(var.instance_profiles)) == toset(keys(local.services)) &&
      alltrue([for profile in values(var.instance_profiles) : can(regex("^[A-Za-z0-9+=,.@_-]{1,128}$", profile))]) &&
      (var.iam_mode == "academy" ? toset(values(var.instance_profiles)) == toset(["LabInstanceProfile"]) :
      length(distinct(values(var.instance_profiles))) == length(local.services) && !contains(values(var.instance_profiles), "LabInstanceProfile"))
    )
    error_message = "Use separate approved profiles per service, or unmodified LabInstanceProfile in Academy mode."
  }
}

variable "data_key_arn" {
  type        = string
  nullable    = false
  description = "Existing approved QA customer-managed KMS key; no new policy or role is created."
  validation {
    condition     = startswith(var.data_key_arn, "arn:aws:kms:us-east-1:${var.expected_account_id}:key/") && length(split("/", var.data_key_arn)) == 2
    error_message = "Use a QA KMS key ARN in the approved account and region."
  }
}

variable "final_snapshot_names" {
  type     = map(string)
  nullable = false
  validation {
    condition = toset(keys(var.final_snapshot_names)) == toset(keys(local.databases)) && alltrue([
      for service, name in var.final_snapshot_names :
      length(name) <= 63 && can(regex("^uio-qa-${service}-[a-z0-9]+(-[a-z0-9]+)*$", name))
    ])
    error_message = "Provide a unique prefixed final snapshot name per owner and teardown."
  }
}

locals {
  zones = toset(["us-east-1a", "us-east-1b"])
  expansion_services = {
    geography-competition = {
      az = "us-east-1a", db_name = "geography_db", db_user = "uio_geography_app", identity = "spiffe://uio/ms-03"
    }
    sources-evidence = {
      az = "us-east-1b", db_name = "evidence_db", db_user = "uio_evidence_app", identity = "spiffe://uio/ms-04"
    }
  }
  commercial_services = {
    products-prices = {
      az = "us-east-1a", db_name = "prices_db", db_user = "uio_prices_app", identity = "spiffe://uio/ms-05"
    }
    suppliers-quotes = {
      az = "us-east-1b", db_name = "suppliers_db", db_user = "uio_suppliers_app", identity = "spiffe://uio/ms-06"
    }
  }
  survey_services = {
    surveys = {
      az = "us-east-1a", db_name = "surveys_db", db_user = "uio_surveys_app", identity = "spiffe://uio/ms-07"
    }
  }
  ten_services = {
    analysis = {
      az = "us-east-1b", db_name = "analysis_db", db_user = "uio_analysis_app", identity = "spiffe://uio/ms-08"
    }
    reports = {
      az = "us-east-1a", db_name = "reports_db", db_user = "uio_reports_app", identity = "spiffe://uio/ms-09"
    }
    audit-retention = {
      az = "us-east-1b", db_name = "audit_db", db_user = "uio_audit_app", identity = "spiffe://uio/ms-10"
    }
  }
  services = merge(local.expansion_services, var.enable_commercial_services ? local.commercial_services : {},
  var.enable_surveys ? local.survey_services : {}, var.enable_ten_services ? local.ten_services : {})
  # The journal has an independent RDS lifecycle and backup stream, but no host or workload identity.
  databases = merge(local.services, var.enable_ten_services ? {
    suppression = { db_name = "suppression_db", db_user = "uio_suppression_app" }
  } : {})
  database_owners = { for key in keys(local.databases) : key => key == "suppression" ? "audit-retention" : key }

}

variable "enable_commercial_services" {
  description = "Add protected MS-05 and MS-06 resources. Keep enabled across closures once provisioned."
  type        = bool
  default     = false
  nullable    = false
}

variable "enable_surveys" {
  type        = bool
  default     = false
  nullable    = false
  description = "Opt in to the protected MS-07 service in the approved seven-service QA account."
  validation {
    condition     = !var.enable_surveys || (var.enable_commercial_services && can(regex("^[0-9]{8}3748$", var.expected_account_id)))
    error_message = "Surveys require the approved commercial QA environment ending in 3748."
  }
}

variable "enable_ten_services" {
  type        = bool
  default     = false
  nullable    = false
  description = "Provision protected MS-08, MS-09 and MS-10 stores and private hosts. Keep enabled after provisioning."
  validation {
    condition     = !var.enable_ten_services || (var.enable_surveys && var.attachment.private_domain == "uio-qa.internal")
    error_message = "Enable all seven earlier services in the approved private QA domain first."
  }
}
