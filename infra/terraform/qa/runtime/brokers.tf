# Storage and placement contract for the proposed self-managed alternative.
# This root does not install unapproved broker software or claim quorum.

resource "aws_vpc_security_group_egress_rule" "automation_amqps" {
  count                        = var.qa_stage == "full" ? 1 : 0
  security_group_id            = aws_security_group.client["automation"].id
  referenced_security_group_id = aws_security_group.client["platform"].id
  ip_protocol                  = "tcp"
  from_port                    = 5671
  to_port                      = 5671
  description                  = "Private n8n AMQPS to RabbitMQ on platform workers"
}

resource "aws_vpc_security_group_ingress_rule" "rabbitmq_automation" {
  count                        = var.qa_stage == "full" ? 1 : 0
  security_group_id            = aws_security_group.client["platform"].id
  referenced_security_group_id = aws_security_group.client["automation"].id
  ip_protocol                  = "tcp"
  from_port                    = 5671
  to_port                      = 5671
  description                  = "Private RabbitMQ AMQPS from the automation task"
}

locals {
  broker_members = merge({}, [for broker in(var.qa_stage == "full" ? ["kafka", "rabbitmq"] : []) : {
    for zone, index in local.zones : "${broker}-${index}" => {
      nodeSelector = { (module.placement.pool_key) = "platform", "topology.kubernetes.io/zone" = zone }
      claim = {
        apiVersion = "v1", kind = "PersistentVolumeClaim"
        metadata   = { name = "${broker}-${index}", namespace = "uio-qa-messaging" }
        spec = {
          storageClassName = "uio-qa-broker"
          accessModes      = ["ReadWriteOnce"]
          resources        = { requests = { storage = "20Gi" } }
        }
      }
    }
  }]...)
}
output "broker_members" { value = local.broker_members }
output "broker_storage_class" {
  value = var.qa_stage == "partial" ? null : {
    apiVersion    = "storage.k8s.io/v1", kind = "StorageClass", metadata = { name = "uio-qa-broker" }
    provisioner   = "ebs.csi.aws.com", volumeBindingMode = "WaitForFirstConsumer"
    reclaimPolicy = "Retain", parameters = { type = "gp3", encrypted = "true" }
  }
}
