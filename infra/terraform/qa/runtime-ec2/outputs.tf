output "application_hosts" {
  description = "Private owner placement; not evidence of service readiness."
  value = { for owner, host in aws_instance.application : owner => {
    instance_id = host.id, private_ip = host.private_ip, hostname = aws_route53_record.application[owner].fqdn
    image       = lookup(local.images, owner, null), database = aws_db_instance.owned[owner].address
  } }
}
output "messaging_contract" {
  value = {
    qa_stage = "partial", studies_environment = {
      UIO_QA_STAGE         = var.enable_studies_broker_delivery ? "full" : "partial"
      UIO_DELIVERY_ENABLED = tostring(var.enable_studies_broker_delivery)
      MESSAGING_PROFILE    = var.enable_studies_broker_delivery ? "mtls" : "qa-partial"
    }, studies_files       = {}, n8n_environment = {}
  }
}
output "future_messaging_attachment" {
  description = "Inputs for a separately reviewed extension; no broker/automation compute, ports or credentials are activated."
  value = {
    vpc_id                     = aws_vpc.qa.id, private_route_table_id = aws_route_table.application.id
    private_subnet_ids         = { for zone, subnet in aws_subnet.application : zone => subnet.id }
    service_security_group_ids = { for owner, group in aws_security_group.client : owner => group.id }
    private_zone_id            = aws_route53_zone.service.zone_id
    studies_hostname           = "studies.${var.private_domain}", public_origin = local.https_enabled ? "https://${var.qa_public_hostname}" : null
    owner_secret_arns          = var.application_secrets == null ? {} : { for owner, bundle in var.application_secrets : owner => bundle.arn }
    preserve                   = ["application hosts", "owned databases", "original QA pending event IDs and payloads", "retained images and recovery assets"]
  }
}
output "iam_mode" { value = var.iam_mode }
output "application_release_enabled" { value = var.enable_application_release }

output "qa_ten_gateway" {
  description = "Nonsecret opt-ins to verify against the approved QA baseline. No deployment authorization."
  value = var.enable_ten_services ? {
    environment                = var.environment
    expected_account_id        = var.expected_account_id
    private_domain             = var.private_domain
    enable_commercial_services = var.enable_commercial_services
    enable_surveys             = var.enable_surveys
    enable_ten_services        = var.enable_ten_services
  } : null
}

output "qa_seven_gateway" {
  description = "Gateway settings for review alongside the five expansion hosts. No release approval."
  value = var.enable_surveys && !var.enable_ten_services ? {
    environment                    = var.environment
    expected_account_id            = var.expected_account_id
    private_domain                 = var.private_domain
    enable_qa_four_service_gateway = var.enable_qa_four_service_gateway
    enable_commercial_services     = var.enable_commercial_services
    enable_surveys                 = var.enable_surveys
    enable_ten_services            = var.enable_ten_services
  } : null
}
