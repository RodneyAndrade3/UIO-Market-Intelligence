variable "enable_qa_notification_callback" {
  description = "Opt MS-01 into the private signed callback using a pinned owner bundle."
  type        = bool
  default     = false
  validation {
    condition     = !var.enable_qa_notification_callback || var.enable_application_release
    error_message = "The callback requires an MS-01 application release."
  }
}

variable "enable_qa_four_service_gateway" {
  description = "Separately enable private gRPC clients for the provisioned QA Geography and Evidence owners."
  type        = bool
  default     = false
  validation {
    condition     = !var.enable_qa_four_service_gateway || var.enable_application_release
    error_message = "The expansion gateway requires an MS-01 application release."
  }
}

variable "enable_commercial_services" {
  description = "Opt the reviewed QA gateway into the two private commercial owners after provisioning."
  type        = bool
  default     = false
  nullable    = false
  validation {
    condition     = !var.enable_commercial_services || var.enable_qa_four_service_gateway
    error_message = "Commercial access requires the reviewed four-service MS-01 gateway."
  }
}

locals {
  owner_runners = {
    accounts-access = var.enable_commercial_services ? "accounts_commercial.py" : var.enable_qa_four_service_gateway ? "accounts_expansion.py" : (var.enable_qa_notification_callback ? "accounts_callback.py" : "host_service.py")
    studies         = var.enable_studies_broker_delivery ? "studies_messaging.py" : "host_service.py"
  }
}

# Only nonsecret release references/code enter the SSM document or Terraform state.
# Updating the image/bundle document updates the service in place, not the EC2 host.
resource "aws_ssm_document" "application" {
  for_each        = local.boot_config
  name            = "uio-qa-${each.key}"
  document_type   = "Command"
  document_format = "JSON"
  content = jsonencode({
    schemaVersion = "2.2"
    description   = "Install the reviewed partial QA owner release without changing its host."
    mainSteps = [{
      action = "aws:runShellScript", name = "ownerRelease"
      inputs = {
        timeoutSeconds = "180"
        runCommand = concat(local.owner_runners[each.key] != "host_service.py" ? [
          each.key == "accounts-access" && var.enable_commercial_services ?
          "set -eu; install -d -m 0700 /opt/uio-qa; umask 077; printf '%s' '${filebase64("${path.module}/accounts_expansion.py")}' | base64 --decode > /opt/uio-qa/accounts_expansion.py" :
          "install -d -m 0700 /opt/uio-qa",
          "umask 077; printf '%s' '${filebase64("${path.module}/host_service.py")}' | base64 --decode > /opt/uio-qa/partial_host_service.py",
          ] : [], each.key == "accounts-access" && var.enable_qa_four_service_gateway && var.enable_qa_notification_callback ? [
          "umask 077; printf '%s' '${filebase64("${path.module}/accounts_callback.py")}' | base64 --decode > /opt/uio-qa/accounts_callback.py",
          ] : [], [templatefile("${path.module}/bootstrap.sh.tftpl", {
            config = base64encode(jsonencode(local.boot_config[each.key]))
            runner = filebase64(format("%s/%s", path.module, local.owner_runners[each.key]))
        })])
      }
    }]
  })
  tags = { Service = each.key }
}
resource "aws_ssm_association" "application" {
  for_each         = local.boot_config
  association_name = "uio-qa-${each.key}"
  name             = aws_ssm_document.application[each.key].name
  document_version = aws_ssm_document.application[each.key].latest_version
  targets {
    key    = "InstanceIds"
    values = [aws_instance.application[each.key].id]
  }
  depends_on = [aws_route53_record.application]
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
  description = "Enable MS-08 through MS-10 on the protected MS-01 gateway."
  validation {
    condition     = !var.enable_ten_services || (var.enable_surveys && var.private_domain == "uio-qa.internal")
    error_message = "The ten-service facade requires all seven earlier services in uio-qa.internal."
  }
}
