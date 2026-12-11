resource "aws_kms_key" "data" {
  description             = "UIO main EBS, RDS, ECR, private secrets and backups"
  enable_key_rotation     = true
  deletion_window_in_days = 30
  lifecycle { prevent_destroy = true }
}

resource "aws_kms_alias" "data" {
  name          = "alias/uio-main-data"
  target_key_id = aws_kms_key.data.key_id
}

module "backups" {
  source      = "../../modules/demo-private-bucket"
  bucket_name = "uio-main-${var.expected_account_id}-recovery"
  kms_key_arn = aws_kms_key.data.arn
}

resource "aws_s3_bucket_policy" "backups" {
  bucket = module.backups.name
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Deny"
      Principal = "*"
      Action    = "s3:*"
      Resource  = [module.backups.arn, "${module.backups.arn}/*"]
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
    }]
  })
}

resource "aws_db_subnet_group" "demo" {
  name       = "uio-main-private"
  subnet_ids = [for subnet in values(aws_subnet.db) : subnet.id]
}

resource "aws_db_parameter_group" "demo" {
  name   = "uio-main-postgres17"
  family = "postgres17"
  parameter {
    name  = "rds.force_ssl"
    value = "1"
  }
}

resource "aws_db_instance" "owner" {
  for_each                      = local.owners
  identifier                    = "uio-main-${each.key}"
  engine                        = "postgres"
  engine_version                = var.postgres_version
  engine_lifecycle_support      = "open-source-rds-extended-support-disabled"
  auto_minor_version_upgrade    = false
  instance_class                = each.value.class
  allocated_storage             = 20
  storage_type                  = "gp3"
  storage_encrypted             = true
  kms_key_id                    = aws_kms_key.data.arn
  publicly_accessible           = false
  multi_az                      = false
  availability_zone             = aws_subnet.app.availability_zone
  db_subnet_group_name          = aws_db_subnet_group.demo.name
  parameter_group_name          = aws_db_parameter_group.demo.name
  vpc_security_group_ids        = [aws_security_group.db[each.key].id]
  db_name                       = each.value.db
  username                      = "uio_admin"
  manage_master_user_password   = true
  master_user_secret_kms_key_id = aws_kms_key.data.arn
  backup_retention_period       = 7
  copy_tags_to_snapshot         = true
  deletion_protection           = true
  skip_final_snapshot           = false
  final_snapshot_identifier     = "uio-main-${each.key}-final"
  tags                          = { Service = each.key }
  lifecycle { prevent_destroy = true }
}

resource "aws_ecr_repository" "owner" {
  for_each             = local.owners
  name                 = "uio/main/${each.key}"
  image_tag_mutability = "IMMUTABLE"
  force_delete         = false
  encryption_configuration {
    encryption_type = "KMS"
    kms_key         = aws_kms_key.data.arn
  }
  image_scanning_configuration { scan_on_push = true }
  tags = { Service = each.key }
  lifecycle { prevent_destroy = true }
}

resource "aws_secretsmanager_secret" "owner" {
  for_each                = local.owners
  name                    = "uio/main/${each.key}-application"
  kms_key_id              = aws_kms_key.data.arn
  recovery_window_in_days = 30
  tags                    = { Service = each.key }
  lifecycle { prevent_destroy = true }
}
