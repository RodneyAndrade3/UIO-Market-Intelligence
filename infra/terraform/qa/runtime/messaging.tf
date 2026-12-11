variable "messaging" {
  description = "Reviewed private endpoints only. This prepares the conditional self-managed alternative; it installs no broker or DNS record."
  type = object({
    kafka_bootstrap_servers  = list(string)
    rabbitmq_studies_host    = string
    rabbitmq_automation_host = string
    rabbitmq_vhost           = string
  })
  default = null
  validation {
    condition = var.messaging == null ? var.qa_stage == "partial" : var.qa_stage == "full" && length(var.messaging.kafka_bootstrap_servers) == 3 && length(distinct(var.messaging.kafka_bootstrap_servers)) == 3 && alltrue([
      for endpoint in var.messaging.kafka_bootstrap_servers : can(regex("^[a-z0-9-]+\\.[a-z0-9.-]+\\.uio-qa-messaging\\.svc\\.cluster\\.local:9093$", endpoint))
    ]) && can(regex("^[a-z0-9-]+\\.uio-qa-messaging\\.svc\\.cluster\\.local$", var.messaging.rabbitmq_studies_host)) && can(regex("^[a-z0-9-]+[a-z0-9.-]*\\.qa\\.internal$", var.messaging.rabbitmq_automation_host)) && var.messaging.rabbitmq_vhost == "uio-qa"
    error_message = "Partial QA requires messaging=null; full QA requires three private Kafka endpoints, in-cluster RabbitMQ, ECS-resolvable AMQPS and uio-qa vhost."
  }
}

output "messaging_contract" {
  description = "Nonsecret release preparation contract, not evidence of broker installation or connectivity."
  value       = { qa_stage = var.qa_stage, studies_environment = local.studies_messaging_environment, n8n_environment = local.n8n_messaging_environment, studies_files = var.qa_stage == "full" ? local.messaging_files : {} }
}

locals {
  messaging_files = jsondecode(file("${path.module}/../../modules/application-placement/messaging-files.json"))
  studies_messaging_environment = var.qa_stage == "partial" ? tomap({
    UIO_QA_STAGE = "partial", UIO_DELIVERY_ENABLED = "false", MESSAGING_PROFILE = "qa-partial"
    }) : merge({
    UIO_QA_STAGE             = "full"
    UIO_DELIVERY_ENABLED     = "true", MESSAGING_PROFILE = "mtls"
    KAFKA_BOOTSTRAP_SERVERS  = join(",", var.messaging.kafka_bootstrap_servers)
    KAFKA_REPLICATION_FACTOR = "3", KAFKA_MIN_INSYNC_REPLICAS = "2"
    RABBITMQ_HOST            = var.messaging.rabbitmq_studies_host, RABBITMQ_PORT = "5671", RABBITMQ_VHOST = var.messaging.rabbitmq_vhost
  }, { for entry in values(local.messaging_files) : entry.property => "/run/uio-messaging/${entry.file}" })
  n8n_messaging_environment = var.qa_stage == "partial" ? {} : {
    UIO_N8N_MESSAGING_PROFILE = "mtls-external"
    UIO_N8N_RABBITMQ_HOST     = var.messaging.rabbitmq_automation_host
    UIO_N8N_RABBITMQ_PORT     = "5671", UIO_N8N_RABBITMQ_VHOST = var.messaging.rabbitmq_vhost
  }
}
