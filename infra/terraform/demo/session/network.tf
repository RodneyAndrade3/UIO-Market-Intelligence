locals {
  domain = "main.uio.internal"
  owners = {
    accounts-access       = { db = "accounts_db", user = "accounts_app", class = "db.t3.micro", id = "ms-01" }
    studies               = { db = "studies_db", user = "studies_app", class = "db.t3.micro", id = "ms-02" }
    geography-competition = { db = "geography_db", user = "geography_app", class = "db.t3.small", id = "ms-03" }
    sources-evidence      = { db = "evidence_db", user = "evidence_app", class = "db.t3.small", id = "ms-04" }
  }
  active_owners = var.session_open ? local.owners : {}
  session       = var.session_open ? toset(["active"]) : toset([])
  # Each connection is additionally authenticated by the service's TLS identity allowlist.
  rpc = {
    facade-studies   = { from = "accounts-access", to = "studies" }
    facade-geography = { from = "accounts-access", to = "geography-competition" }
    facade-evidence  = { from = "accounts-access", to = "sources-evidence" }
    geography-study  = { from = "geography-competition", to = "studies" }
    evidence-study   = { from = "sources-evidence", to = "studies" }
    evidence-geo     = { from = "sources-evidence", to = "geography-competition" }
  }
}

data "aws_availability_zones" "available" { state = "available" }

resource "aws_vpc" "main" {
  cidr_block           = "10.83.0.0/20"
  enable_dns_support   = true
  enable_dns_hostnames = true
  tags                 = { Name = "uio-main" }
  lifecycle { prevent_destroy = true }
}

resource "aws_subnet" "app" {
  vpc_id            = aws_vpc.main.id
  availability_zone = data.aws_availability_zones.available.names[0]
  cidr_block        = "10.83.1.0/24"
  tags              = { Name = "uio-main-application" }
}

resource "aws_subnet" "db" {
  for_each          = { first = 2, second = 3 }
  vpc_id            = aws_vpc.main.id
  availability_zone = data.aws_availability_zones.available.names[each.value - 2]
  cidr_block        = "10.83.${each.value}.0/24"
  tags              = { Name = "uio-main-data-${each.key}" }
}

resource "aws_route_table" "app" { vpc_id = aws_vpc.main.id }

resource "aws_route_table_association" "app" {
  subnet_id      = aws_subnet.app.id
  route_table_id = aws_route_table.app.id
}

resource "aws_internet_gateway" "session" {
  for_each = local.session
  vpc_id   = aws_vpc.main.id
}

resource "aws_subnet" "egress" {
  for_each          = local.session
  vpc_id            = aws_vpc.main.id
  availability_zone = aws_subnet.app.availability_zone
  cidr_block        = "10.83.0.0/24"
  tags              = { Name = "uio-main-egress" }
}

resource "aws_route_table" "egress" {
  for_each = local.session
  vpc_id   = aws_vpc.main.id
}

resource "aws_route_table_association" "egress" {
  for_each       = local.session
  subnet_id      = aws_subnet.egress[each.key].id
  route_table_id = aws_route_table.egress[each.key].id
}

resource "aws_route" "internet" {
  for_each               = local.session
  route_table_id         = aws_route_table.egress[each.key].id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.session[each.key].id
}

resource "aws_eip" "nat" {
  for_each = local.session
  domain   = "vpc"
}

resource "aws_nat_gateway" "session" {
  for_each      = local.session
  allocation_id = aws_eip.nat[each.key].id
  subnet_id     = aws_subnet.egress[each.key].id
  depends_on    = [aws_route.internet, aws_route_table_association.egress]
}

resource "aws_route" "app_egress" {
  for_each               = local.session
  route_table_id         = aws_route_table.app.id
  destination_cidr_block = "0.0.0.0/0"
  nat_gateway_id         = aws_nat_gateway.session[each.key].id
}

resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.main.id
  service_name      = "com.amazonaws.us-east-1.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.app.id]
}

resource "aws_route53_zone" "private" {
  name = local.domain
  vpc { vpc_id = aws_vpc.main.id }
}

resource "aws_route53_record" "owner" {
  for_each = local.active_owners
  zone_id  = aws_route53_zone.private.zone_id
  name     = "${each.key}.${local.domain}"
  type     = "A"
  ttl      = 30
  records  = [aws_instance.owner[each.key].private_ip]
}

resource "aws_security_group" "owner" {
  for_each    = local.owners
  name        = "uio-main-${each.key}"
  description = "Private owner ${each.value.id}"
  vpc_id      = aws_vpc.main.id
  tags        = { Service = each.key }
}

resource "aws_security_group" "db" {
  for_each    = local.owners
  name        = "uio-main-db-${each.key}"
  description = "Only the associated owner connects over PostgreSQL TLS"
  vpc_id      = aws_vpc.main.id
  tags        = { Service = each.key }
}

resource "aws_vpc_security_group_ingress_rule" "rpc" {
  for_each                     = local.rpc
  security_group_id            = aws_security_group.owner[each.value.to].id
  referenced_security_group_id = aws_security_group.owner[each.value.from].id
  ip_protocol                  = "tcp"
  from_port                    = 9091
  to_port                      = 9091
}

resource "aws_vpc_security_group_egress_rule" "rpc" {
  for_each                     = local.rpc
  security_group_id            = aws_security_group.owner[each.value.from].id
  referenced_security_group_id = aws_security_group.owner[each.value.to].id
  ip_protocol                  = "tcp"
  from_port                    = 9091
  to_port                      = 9091
}

resource "aws_vpc_security_group_ingress_rule" "db" {
  for_each                     = local.owners
  security_group_id            = aws_security_group.db[each.key].id
  referenced_security_group_id = aws_security_group.owner[each.key].id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

resource "aws_vpc_security_group_egress_rule" "db" {
  for_each                     = local.owners
  security_group_id            = aws_security_group.owner[each.key].id
  referenced_security_group_id = aws_security_group.db[each.key].id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

resource "aws_vpc_security_group_egress_rule" "https" {
  for_each          = local.owners
  security_group_id = aws_security_group.owner[each.key].id
  description       = "TLS to SSM, ECR, AWS APIs and the isolated authentication issuer"
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}
