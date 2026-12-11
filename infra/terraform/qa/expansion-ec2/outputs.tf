output "qa_expansion" {
  description = "Private release references for the two new owners. Workload bundles have no version until approved material is published."
  value = {
    environment         = "qa"
    expected_account_id = var.expected_account_id
    aws_region          = "us-east-1"
    data_key_arn        = var.data_key_arn
    owners = { for owner, host in aws_instance.application : owner => {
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
    } }
  }
}
