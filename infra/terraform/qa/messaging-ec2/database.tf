resource "aws_db_subnet_group" "automation" {
  name       = "uio-qa-ec2-messaging-automation"
  subnet_ids = sort(values(var.attachment.private_subnet_ids))
  depends_on = [terraform_data.attachment]
}

resource "aws_db_parameter_group" "automation" {
  name   = "uio-qa-ec2-messaging-automation"
  family = "postgres17"
  parameter {
    name         = "rds.force_ssl"
    value        = "1"
    apply_method = "pending-reboot"
  }
}

resource "aws_db_instance" "automation" {
  identifier                    = "uio-qa-ec2-messaging-automation"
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
  db_subnet_group_name          = aws_db_subnet_group.automation.name
  parameter_group_name          = aws_db_parameter_group.automation.name
  vpc_security_group_ids        = [aws_security_group.messaging["database"].id]
  username                      = "uio_admin"
  manage_master_user_password   = true
  master_user_secret_kms_key_id = var.data_key_arn
  backup_retention_period       = 7
  deletion_protection           = true
  skip_final_snapshot           = false
  final_snapshot_identifier     = "uio-qa-ec2-messaging-automation-final"
  copy_tags_to_snapshot         = true
  tags                          = { Service = "automation" }
  lifecycle {
    prevent_destroy = true
  }
}
