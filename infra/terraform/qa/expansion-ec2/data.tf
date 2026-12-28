resource "aws_db_subnet_group" "expansion" {
  name       = "uio-qa-expansion"
  subnet_ids = values(var.attachment.database_subnet_ids)
  depends_on = [terraform_data.approved_attachment]
}

resource "aws_security_group" "database" {
  for_each    = local.databases
  name_prefix = "uio-qa-db-${each.key}-"
  vpc_id      = var.attachment.vpc_id
  tags        = { Service = each.key }
  depends_on  = [terraform_data.approved_attachment]
}

resource "aws_vpc_security_group_ingress_rule" "postgres" {
  for_each                     = local.databases
  security_group_id            = aws_security_group.database[each.key].id
  referenced_security_group_id = aws_security_group.application[local.database_owners[each.key]].id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

resource "aws_vpc_security_group_egress_rule" "postgres" {
  for_each                     = local.databases
  security_group_id            = aws_security_group.application[local.database_owners[each.key]].id
  referenced_security_group_id = aws_security_group.database[each.key].id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

resource "aws_db_instance" "owned" {
  for_each                      = local.databases
  identifier                    = "uio-qa-${each.key}"
  engine                        = "postgres"
  engine_version                = "17.7"
  auto_minor_version_upgrade    = false
  instance_class                = "db.t3.micro"
  allocated_storage             = 20
  storage_type                  = "gp3"
  storage_encrypted             = true
  kms_key_id                    = var.data_key_arn
  publicly_accessible           = false
  multi_az                      = true
  db_subnet_group_name          = aws_db_subnet_group.expansion.name
  vpc_security_group_ids        = [aws_security_group.database[each.key].id]
  db_name                       = each.value.db_name
  username                      = "uio_admin"
  manage_master_user_password   = true
  master_user_secret_kms_key_id = var.data_key_arn
  backup_retention_period       = 7
  skip_final_snapshot           = false
  final_snapshot_identifier     = var.final_snapshot_names[each.key]
  copy_tags_to_snapshot         = true
  deletion_protection           = true
  tags                          = { Service = each.key }

  lifecycle { prevent_destroy = true }
}

resource "aws_ecr_repository" "image" {
  for_each             = local.services
  name                 = "uio/qa/${each.key}"
  image_tag_mutability = "IMMUTABLE"
  force_delete         = false
  encryption_configuration {
    encryption_type = "KMS"
    kms_key         = var.data_key_arn
  }
  image_scanning_configuration { scan_on_push = true }
  tags = { Service = each.key }
  lifecycle { prevent_destroy = true }
  depends_on = [terraform_data.approved_attachment]
}

resource "aws_cloudwatch_log_group" "application" {
  for_each          = local.services
  name              = "/uio/qa/${each.key}"
  kms_key_id        = var.data_key_arn
  retention_in_days = 7
  tags              = { Service = each.key }
  lifecycle { prevent_destroy = true }
  depends_on = [terraform_data.approved_attachment]
}

resource "aws_secretsmanager_secret" "application" {
  for_each                = local.services
  name                    = "uio/qa/${each.key}-application"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = 30
  tags                    = { Service = each.key }
  lifecycle { prevent_destroy = true }
  depends_on = [terraform_data.approved_attachment]
}

# Retain private PDFs across releases and host replacements. Never format a disk on boot.
resource "aws_ebs_volume" "reports" {
  count             = var.enable_ten_services ? 1 : 0
  availability_zone = local.ten_services.reports.az
  encrypted         = true
  kms_key_id        = var.data_key_arn
  type              = "gp3"
  size              = 10
  tags              = { Service = "reports", Name = "uio-qa-reports-private" }
  lifecycle { prevent_destroy = true }
  depends_on = [terraform_data.approved_attachment]
}

resource "aws_volume_attachment" "reports" {
  count                          = var.enable_ten_services ? 1 : 0
  device_name                    = "/dev/sdf"
  volume_id                      = aws_ebs_volume.reports[0].id
  instance_id                    = aws_instance.application["reports"].id
  stop_instance_before_detaching = true
}
