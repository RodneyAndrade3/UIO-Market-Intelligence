output "backend" {
  value = { account = var.expected_account_id, bucket = local.state_bucket, key_arn = aws_kms_key.state.arn, region = "us-east-1", profile = "default" }
}
output "data_key_arn" { value = aws_kms_key.data.arn }
output "instance_profiles" { value = var.iam_mode == "academy" ? { for owner in local.owners : owner => data.aws_iam_instance_profile.academy[0].name } : { for owner, profile in aws_iam_instance_profile.owner : owner => profile.name } }
output "iam_mode" { value = var.iam_mode }
output "owner_secret_arns" { value = { for owner, secret in aws_secretsmanager_secret.owner : owner => secret.arn } }
output "scope" { value = "QA bootstrap only: no instances, VPC, RDS, ALB, ECR publication, secret values or public DNS changes." }
