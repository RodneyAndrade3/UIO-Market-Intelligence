locals {
  inventory = {
    environment         = "qa"
    expected_account_id = var.expected_account_id
    aws_region          = "us-east-1"
    data_key_arn        = var.data_key_arn
  }
  owner_inventory = { for owner, host in aws_instance.application : owner => merge({
    instance_id                     = host.id
    private_dns                     = aws_route53_record.application[owner].fqdn
    db_address                      = aws_db_instance.owned[owner].address
    db_port                         = aws_db_instance.owned[owner].port
    db_name                         = local.services[owner].db_name
    ecr_repository_name             = aws_ecr_repository.image[owner].name
    ecr_repository_url              = aws_ecr_repository.image[owner].repository_url
    runtime_secret_arn              = aws_secretsmanager_secret.application[owner].arn
    log_group                       = aws_cloudwatch_log_group.application[owner].name
    ssm_release_document            = aws_ssm_document.operation["${owner}/release"].name
    ssm_release_document_version    = aws_ssm_document.operation["${owner}/release"].latest_version
    ssm_release_document_hash       = aws_ssm_document.operation["${owner}/release"].hash
    ssm_first_seed_document         = aws_ssm_document.operation["${owner}/first-seed"].name
    ssm_first_seed_document_version = aws_ssm_document.operation["${owner}/first-seed"].latest_version
    ssm_first_seed_document_hash    = aws_ssm_document.operation["${owner}/first-seed"].hash
    }, owner == "audit-retention" ? {
    journal_db_address = aws_db_instance.owned["suppression"].address
    journal_db_name    = local.databases.suppression.db_name
    } : {}, owner == "audit-retention" ? {
    journal_db_port = aws_db_instance.owned["suppression"].port
  } : {}) }
}

output "qa_expansion" {
  description = "Private release references for MS-03 and MS-04 only."
  value = merge(local.inventory, {
    owners = { for name in keys(local.expansion_services) : name => local.owner_inventory[name] }
  }, var.enable_commercial_services ? { enable_commercial_services = true } : {}, var.enable_surveys ? { enable_surveys = true } : {}, var.enable_ten_services ? { enable_ten_services = true } : {})
}

output "qa_commercial" {
  description = "Separate private MS-05/MS-06 inventory. Add approved bundle versions outside Terraform."
  value = var.enable_commercial_services ? merge(local.inventory, {
    enable_commercial_services = true
    owners                     = { for name, spec in local.owner_inventory : name => spec if contains(keys(local.commercial_services), name) }
  }) : null
}

output "qa_seven" {
  description = "Private MS-05 to MS-07 inventory for the separately approved seven-service release."
  value = var.enable_surveys && !var.enable_ten_services ? merge(local.inventory, {
    enable_commercial_services = true
    enable_surveys             = true
    owners                     = { for name, spec in local.owner_inventory : name => spec if !contains(keys(local.expansion_services), name) }
  }) : null
}

output "qa_ten" {
  description = "MS-05 to MS-10 private inventory. Pin each approved bundle version independently."
  value = var.enable_ten_services ? merge(local.inventory, {
    enable_commercial_services = true
    enable_surveys             = true
    enable_ten_services        = true
    owners                     = { for name, spec in local.owner_inventory : name => spec if !contains(keys(local.expansion_services), name) }
  }) : null
}

output "qa_audit_provision" {
  description = "Operator-only bootstrap after both database seeds. Never invoked by Terraform or service start."
  value = var.enable_ten_services ? {
    document = aws_ssm_document.operation["audit-retention/provision"].name
    version  = aws_ssm_document.operation["audit-retention/provision"].latest_version
    hash     = aws_ssm_document.operation["audit-retention/provision"].hash
  } : null
}

output "qa_reports_volume_id" {
  description = "Operator must check and mount this encrypted volume before the first MS-09 release."
  value       = one(aws_ebs_volume.reports[*].id)
}
