output "owner_runtime" {
  description = "References only. Restrict the real output to the authorized main operator."
  value = {
    for owner, spec in local.owners : owner => {
      instance_id   = try(aws_instance.owner[owner].id, null)
      hostname      = "${owner}.${local.domain}"
      db_host       = aws_db_instance.owner[owner].address
      db_name       = spec.db
      db_user       = spec.user
      admin_secret  = aws_db_instance.owner[owner].master_user_secret[0].secret_arn
      bundle_secret = aws_secretsmanager_secret.owner[owner].arn
      repository    = aws_ecr_repository.owner[owner].repository_url
    }
  }
}

output "recovery_bucket" { value = module.backups.name }
output "data_key_arn" { value = aws_kms_key.data.arn }
output "web_bucket" { value = module.web.name }
output "web_preview_domain" { value = one(aws_cloudfront_distribution.preview[*].domain_name) }
