variable "network_cidr" {
  type = string
  validation {
    condition     = can(cidrsubnet(var.network_cidr, 4, 13)) && can(regex("^10\\.[0-9]+\\.0\\.0/16$", var.network_cidr))
    error_message = "Supply a reviewed non-overlapping private 10.x.0.0/16."
  }
}
locals {
  zones    = { "us-east-1a" = 0, "us-east-1b" = 1 }
  services = { "accounts-access" = "us-east-1a", studies = "us-east-1b" }
}
resource "aws_vpc" "qa" {
  cidr_block           = var.network_cidr
  enable_dns_hostnames = true
  enable_dns_support   = true
  tags                 = { Name = "uio-qa-ec2" }
}
resource "aws_internet_gateway" "egress" { vpc_id = aws_vpc.qa.id }
resource "aws_subnet" "public" {
  for_each          = local.zones
  vpc_id            = aws_vpc.qa.id
  availability_zone = each.key
  cidr_block        = cidrsubnet(var.network_cidr, 4, each.value)
}
resource "aws_subnet" "application" {
  for_each          = local.zones
  vpc_id            = aws_vpc.qa.id
  availability_zone = each.key
  cidr_block        = cidrsubnet(var.network_cidr, 4, 4 + each.value)
}
resource "aws_subnet" "database" {
  for_each          = local.zones
  vpc_id            = aws_vpc.qa.id
  availability_zone = each.key
  cidr_block        = cidrsubnet(var.network_cidr, 4, 8 + each.value)
}
resource "aws_route_table" "public" {
  vpc_id = aws_vpc.qa.id
  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.egress.id
  }
}
resource "aws_route_table_association" "public" {
  for_each       = aws_subnet.public
  subnet_id      = each.value.id
  route_table_id = aws_route_table.public.id
}
# QA accepts a single egress failure domain. No additional EC2 NAT/bastion host.
resource "aws_eip" "nat" { domain = "vpc" }
resource "aws_nat_gateway" "egress" {
  allocation_id = aws_eip.nat.id
  subnet_id     = aws_subnet.public["us-east-1a"].id
  depends_on    = [aws_internet_gateway.egress]
}
resource "aws_route_table" "application" {
  vpc_id = aws_vpc.qa.id
  route {
    cidr_block     = "0.0.0.0/0"
    nat_gateway_id = aws_nat_gateway.egress.id
  }
}
resource "aws_route_table_association" "application" {
  for_each       = aws_subnet.application
  subnet_id      = each.value.id
  route_table_id = aws_route_table.application.id
}
resource "aws_security_group" "client" {
  for_each    = local.services
  name_prefix = "uio-qa-${each.key}-"
  vpc_id      = aws_vpc.qa.id
  tags        = { Service = each.key }
}
# Host ECR, SSM, Secrets Manager and private application identity-provider access.
resource "aws_vpc_security_group_egress_rule" "https" {
  for_each          = local.services
  security_group_id = aws_security_group.client[each.key].id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}
resource "aws_vpc_security_group_ingress_rule" "grpc" {
  security_group_id            = aws_security_group.client["studies"].id
  referenced_security_group_id = aws_security_group.client["accounts-access"].id
  ip_protocol                  = "tcp"
  from_port                    = 9091
  to_port                      = 9091
}
resource "aws_vpc_security_group_egress_rule" "grpc" {
  security_group_id            = aws_security_group.client["accounts-access"].id
  referenced_security_group_id = aws_security_group.client["studies"].id
  ip_protocol                  = "tcp"
  from_port                    = 9091
  to_port                      = 9091
}
variable "private_domain" {
  type        = string
  description = "Approved private zone, also used by service certificate SANs. Never a public DNS change."
  validation {
    condition     = can(regex("^[a-z0-9-]+(\\.[a-z0-9-]+)*\\.internal$", var.private_domain))
    error_message = "Supply an approved private .internal service domain."
  }
}
resource "aws_route53_zone" "service" {
  name = var.private_domain
  vpc { vpc_id = aws_vpc.qa.id }
}
resource "aws_route53_record" "application" {
  for_each = local.services
  zone_id  = aws_route53_zone.service.zone_id
  name     = "${each.key}.${var.private_domain}"
  type     = "A"
  ttl      = 30
  records  = [aws_instance.application[each.key].private_ip]
}
