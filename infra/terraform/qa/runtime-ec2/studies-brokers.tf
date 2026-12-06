variable "studies_broker_security_group_id" {
  description = "Existing private QA broker security group. Allows Studies to reach the Kafka and RabbitMQ TLS client listeners."
  type        = string
  default     = null
  validation {
    condition     = var.studies_broker_security_group_id == null ? true : can(regex("^sg-[0-9a-f]+$", var.studies_broker_security_group_id))
    error_message = "Supply the approved private QA broker security group ID."
  }
}

variable "enable_studies_broker_delivery" {
  description = "Explicit MS-02-only release switch. Requires a pinned Studies bundle version containing its own broker credentials."
  type        = bool
  default     = false
  validation {
    condition     = !var.enable_studies_broker_delivery || (var.enable_application_release && var.studies_broker_security_group_id != null)
    error_message = "MS-02 delivery requires an application release and the private broker security group."
  }
}

data "aws_security_group" "studies_brokers" {
  count = var.studies_broker_security_group_id == null ? 0 : 1
  id    = var.studies_broker_security_group_id
  lifecycle {
    postcondition {
      condition = (
        self.vpc_id == aws_vpc.qa.id &&
        lookup(self.tags, "Project", "") == "UIO-Market-Intelligence" &&
        lookup(self.tags, "Environment", "") == "qa" &&
        lookup(self.tags, "Service", "") == "brokers"
      )
      error_message = "The client can only connect to the broker group in the same QA VPC."
    }
  }
}

resource "aws_vpc_security_group_egress_rule" "studies_brokers" {
  for_each                     = var.studies_broker_security_group_id == null ? {} : { kafka = 9093, rabbitmq = 5671 }
  security_group_id            = aws_security_group.client["studies"].id
  referenced_security_group_id = data.aws_security_group.studies_brokers[0].id
  ip_protocol                  = "tcp"
  from_port                    = each.value
  to_port                      = each.value
}
