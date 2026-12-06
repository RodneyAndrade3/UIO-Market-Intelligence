data "aws_vpc" "qa" {
  id = var.attachment.vpc_id
}

data "aws_route_table" "qa" {
  route_table_id = var.attachment.private_route_table_id
}

data "aws_subnet" "application" {
  for_each = var.attachment.private_subnet_ids
  id       = each.value
}

data "aws_security_group" "studies" {
  id = var.attachment.studies_security_group
}

resource "terraform_data" "attachment" {
  input = var.attachment
  lifecycle {
    precondition {
      condition = (
        lookup(data.aws_vpc.qa.tags, "Project", "") == "UIO-Market-Intelligence" &&
        lookup(data.aws_vpc.qa.tags, "Environment", "") == "qa" &&
        data.aws_route_table.qa.vpc_id == data.aws_vpc.qa.id &&
        data.aws_security_group.studies.vpc_id == data.aws_vpc.qa.id &&
        lookup(data.aws_security_group.studies.tags, "Service", "") == "studies" &&
        alltrue([for az, subnet in data.aws_subnet.application : subnet.vpc_id == data.aws_vpc.qa.id && subnet.availability_zone == az && !subnet.map_public_ip_on_launch])
      )
      error_message = "The attachment must match the existing private QA VPC, route table, Studies security group and subnet placement."
    }
  }
}

resource "aws_subnet" "platform" {
  vpc_id                  = data.aws_vpc.qa.id
  availability_zone       = var.third_subnet.availability_zone
  cidr_block              = var.third_subnet.cidr
  map_public_ip_on_launch = false
  tags                    = { Name = "uio-qa-messaging-platform", Service = "messaging" }
  depends_on              = [terraform_data.attachment]
}

resource "aws_route_table_association" "platform" {
  subnet_id      = aws_subnet.platform.id
  route_table_id = data.aws_route_table.qa.id
}

resource "aws_security_group" "messaging" {
  for_each    = toset(["brokers", "automation", "database"])
  name        = "uio-qa-ec2-messaging-${each.key}"
  description = "Private QA messaging ${each.key}"
  vpc_id      = data.aws_vpc.qa.id
  tags        = { Service = each.key }
  depends_on  = [terraform_data.attachment]
}

locals {
  broker_peers = toset(["9094", "9095", "4369", "25672"])
  broker_clients = {
    studies-kafka     = { group = data.aws_security_group.studies.id, port = 9093 }
    studies-rabbit    = { group = data.aws_security_group.studies.id, port = 5671 }
    automation-rabbit = { group = aws_security_group.messaging["automation"].id, port = 5671 }
  }
}

resource "aws_vpc_security_group_ingress_rule" "broker_peer" {
  for_each                     = local.broker_peers
  ip_protocol                  = "tcp"
  from_port                    = tonumber(each.key)
  to_port                      = tonumber(each.key)
  security_group_id            = aws_security_group.messaging["brokers"].id
  referenced_security_group_id = aws_security_group.messaging["brokers"].id
}

resource "aws_vpc_security_group_egress_rule" "broker_peer" {
  for_each                     = local.broker_peers
  ip_protocol                  = "tcp"
  from_port                    = tonumber(each.key)
  to_port                      = tonumber(each.key)
  security_group_id            = aws_security_group.messaging["brokers"].id
  referenced_security_group_id = aws_security_group.messaging["brokers"].id
}

resource "aws_vpc_security_group_ingress_rule" "broker_client" {
  for_each                     = local.broker_clients
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
  security_group_id            = aws_security_group.messaging["brokers"].id
  referenced_security_group_id = each.value.group
}

resource "aws_vpc_security_group_egress_rule" "automation_rabbit" {
  security_group_id            = aws_security_group.messaging["automation"].id
  referenced_security_group_id = aws_security_group.messaging["brokers"].id
  ip_protocol                  = "tcp"
  from_port                    = 5671
  to_port                      = 5671
}

resource "aws_vpc_security_group_egress_rule" "https" {
  for_each          = toset(["brokers", "automation"])
  security_group_id = aws_security_group.messaging[each.key].id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}

resource "aws_vpc_security_group_ingress_rule" "postgres" {
  security_group_id            = aws_security_group.messaging["database"].id
  referenced_security_group_id = aws_security_group.messaging["automation"].id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

resource "aws_vpc_security_group_egress_rule" "postgres" {
  security_group_id            = aws_security_group.messaging["automation"].id
  referenced_security_group_id = aws_security_group.messaging["database"].id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}
