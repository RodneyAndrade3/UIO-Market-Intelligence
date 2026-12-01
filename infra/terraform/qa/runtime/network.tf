variable "network_cidr" {
  type = string
  validation {
    condition     = can(cidrsubnet(var.network_cidr, 4, 8)) && can(regex("^10\\.[0-9]+\\.0\\.0/16$", var.network_cidr))
    error_message = "Supply a reviewed non-overlapping private 10.x.0.0/16."
  }
}

locals {
  zones           = { "us-east-1a" = 0, "us-east-1b" = 1, "us-east-1c" = 2 }
  private_subnets = [for subnet in aws_subnet.private : subnet.id]
}

resource "aws_vpc" "qa" {
  cidr_block           = var.network_cidr
  enable_dns_hostnames = true
  enable_dns_support   = true
  tags                 = { Name = "uio-qa-session" }
}

resource "aws_internet_gateway" "egress" {
  vpc_id = aws_vpc.qa.id
}

resource "aws_subnet" "public" {
  for_each          = local.zones
  vpc_id            = aws_vpc.qa.id
  availability_zone = each.key
  cidr_block        = cidrsubnet(var.network_cidr, 4, each.value)
}

resource "aws_subnet" "private" {
  for_each          = local.zones
  vpc_id            = aws_vpc.qa.id
  availability_zone = each.key
  cidr_block        = cidrsubnet(var.network_cidr, 4, 3 + each.value)
  tags              = { "kubernetes.io/role/internal-elb" = "1" }
}

resource "aws_subnet" "database" {
  for_each          = local.zones
  vpc_id            = aws_vpc.qa.id
  availability_zone = each.key
  cidr_block        = cidrsubnet(var.network_cidr, 4, 6 + each.value)
}

resource "aws_subnet" "ingress" {
  for_each          = local.zones
  vpc_id            = aws_vpc.qa.id
  availability_zone = each.key
  cidr_block        = cidrsubnet(var.network_cidr, 4, 9 + each.value)
  tags              = { Service = "ingress" }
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

resource "aws_eip" "nat" {
  for_each = local.zones
  domain   = "vpc"
}

resource "aws_nat_gateway" "egress" {
  for_each      = aws_subnet.public
  allocation_id = aws_eip.nat[each.key].id
  subnet_id     = each.value.id
  depends_on    = [aws_internet_gateway.egress]
}

resource "aws_route_table" "private" {
  for_each = local.zones
  vpc_id   = aws_vpc.qa.id
  route {
    cidr_block     = "0.0.0.0/0"
    nat_gateway_id = aws_nat_gateway.egress[each.key].id
  }
}

resource "aws_route_table_association" "private" {
  for_each       = aws_subnet.private
  subnet_id      = each.value.id
  route_table_id = aws_route_table.private[each.key].id
}
