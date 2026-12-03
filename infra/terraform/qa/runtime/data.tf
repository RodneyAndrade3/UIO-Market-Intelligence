variable "recovery" {
  description = "Explicit baseline per owner. Use null only for an approved first-session seed. Use a fresh final snapshot name on each teardown."
  type        = map(object({ snapshot_arn = string, final_snapshot_name = string }))
  validation {
    condition = toset(keys(var.recovery)) == toset(concat(["accounts-access", "studies"], var.qa_stage == "full" ? ["automation"] : [])) && alltrue([
      for service, item in var.recovery :
      (item.snapshot_arn == null ? true : startswith(item.snapshot_arn, "arn:aws:rds:us-east-1:${var.expected_account_id}:snapshot:uio-qa-${service}-")) &&
      can(regex("^uio-qa-${service}-[a-z0-9]+(-[a-z0-9]+)*$", item.final_snapshot_name))
    ])
    error_message = "Specify the appropriate QA source and unique destination snapshot for each owner."
  }
}
resource "aws_db_subnet_group" "qa" {
  name       = "uio-qa-session"
  subnet_ids = [for subnet in aws_subnet.database : subnet.id]
}
resource "aws_security_group" "database" {
  for_each    = var.recovery
  name_prefix = "uio-qa-db-${each.key}-"
  vpc_id      = aws_vpc.qa.id
  tags        = { Service = each.key }
}
resource "aws_vpc_security_group_ingress_rule" "postgres" {
  for_each                     = var.recovery
  security_group_id            = aws_security_group.database[each.key].id
  referenced_security_group_id = aws_security_group.client[each.key].id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}
resource "aws_vpc_security_group_egress_rule" "postgres" {
  for_each                     = var.recovery
  security_group_id            = aws_security_group.client[each.key].id
  referenced_security_group_id = aws_security_group.database[each.key].id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}
resource "aws_db_instance" "owned" {
  for_each                    = var.recovery
  identifier                  = "uio-qa-${each.key}"
  engine                      = "postgres"
  engine_version              = "17.7"
  auto_minor_version_upgrade  = false
  instance_class              = "db.t3.micro"
  allocated_storage           = 20
  storage_type                = "gp3"
  storage_encrypted           = true
  publicly_accessible         = false
  multi_az                    = true
  db_subnet_group_name        = aws_db_subnet_group.qa.name
  vpc_security_group_ids      = [aws_security_group.database[each.key].id]
  snapshot_identifier         = each.value.snapshot_arn
  db_name                     = each.value.snapshot_arn == null ? lookup({ "accounts-access" = "accounts_db", studies = "studies_db", automation = "automation" }, each.key) : null
  username                    = each.value.snapshot_arn == null ? "uio_admin" : null
  manage_master_user_password = true
  backup_retention_period     = 7
  skip_final_snapshot         = false
  final_snapshot_identifier   = each.value.final_snapshot_name
  copy_tags_to_snapshot       = true
  tags                        = { Service = each.key }
}
