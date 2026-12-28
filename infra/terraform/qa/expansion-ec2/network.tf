locals {
  subnets = merge(
    { for zone, id in var.attachment.application_subnet_ids : "application/${zone}" => id },
    { for zone, id in var.attachment.database_subnet_ids : "database/${zone}" => id },
  )
  base_grpc_routes = {
    accounts_geography = { source = "accounts-access", target = "geography-competition" }
    accounts_evidence  = { source = "accounts-access", target = "sources-evidence" }
    geography_studies  = { source = "geography-competition", target = "studies" }
    evidence_studies   = { source = "sources-evidence", target = "studies" }
    evidence_geography = { source = "sources-evidence", target = "geography-competition" }
  }
  commercial_grpc_routes = {
    accounts_prices    = { source = "accounts-access", target = "products-prices" }
    accounts_suppliers = { source = "accounts-access", target = "suppliers-quotes" }
    evidence_prices    = { source = "sources-evidence", target = "products-prices" }
    evidence_suppliers = { source = "sources-evidence", target = "suppliers-quotes" }
    prices_studies     = { source = "products-prices", target = "studies" }
    suppliers_studies  = { source = "suppliers-quotes", target = "studies" }
    prices_evidence    = { source = "products-prices", target = "sources-evidence" }
    suppliers_evidence = { source = "suppliers-quotes", target = "sources-evidence" }
    prices_geography   = { source = "products-prices", target = "geography-competition" }
  }
  survey_grpc_routes = {
    accounts_surveys = { source = "accounts-access", target = "surveys" }
    surveys_studies  = { source = "surveys", target = "studies" }
  }
  ten_grpc_routes = {
    accounts_analysis = { source = "accounts-access", target = "analysis" }
    accounts_reports  = { source = "accounts-access", target = "reports" }
    accounts_audit    = { source = "accounts-access", target = "audit-retention" }
    analysis_studies  = { source = "analysis", target = "studies" }
    analysis_evidence = { source = "analysis", target = "sources-evidence" }
    reports_studies   = { source = "reports", target = "studies" }
    reports_analysis  = { source = "reports", target = "analysis" }
  }
  grpc_routes = merge(local.base_grpc_routes, var.enable_commercial_services ? local.commercial_grpc_routes : {},
  var.enable_surveys ? local.survey_grpc_routes : {}, var.enable_ten_services ? local.ten_grpc_routes : {})
  service_security_groups = merge(
    var.attachment.service_security_group_ids,
    { for owner, group in aws_security_group.application : owner => group.id },
  )
}

data "aws_subnet" "private" {
  for_each = local.subnets
  id       = each.value
}

data "aws_security_group" "existing" {
  for_each = var.attachment.service_security_group_ids
  id       = each.value
}

data "aws_route53_zone" "existing" {
  name         = var.attachment.private_domain
  private_zone = true
  vpc_id       = var.attachment.vpc_id
}

resource "aws_security_group" "application" {
  for_each    = local.services
  name_prefix = "uio-qa-${each.key}-"
  vpc_id      = var.attachment.vpc_id
  tags        = { Service = each.key }
  depends_on  = [terraform_data.approved_attachment]
}

# The existing application subnets already provide NAT egress to AWS APIs and the
# pinned PostgreSQL seed image. No host has a public IP or public ingress rule.
resource "aws_vpc_security_group_egress_rule" "https" {
  for_each          = local.services
  security_group_id = aws_security_group.application[each.key].id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}

resource "aws_vpc_security_group_ingress_rule" "grpc" {
  for_each                     = local.grpc_routes
  security_group_id            = local.service_security_groups[each.value.target]
  referenced_security_group_id = local.service_security_groups[each.value.source]
  ip_protocol                  = "tcp"
  from_port                    = 9091
  to_port                      = 9091
}

resource "aws_vpc_security_group_egress_rule" "grpc" {
  for_each                     = local.grpc_routes
  security_group_id            = local.service_security_groups[each.value.source]
  referenced_security_group_id = local.service_security_groups[each.value.target]
  ip_protocol                  = "tcp"
  from_port                    = 9091
  to_port                      = 9091
}

resource "aws_route53_record" "application" {
  for_each = local.services
  zone_id  = data.aws_route53_zone.existing.zone_id
  name     = "${each.key}.${var.attachment.private_domain}"
  type     = "A"
  ttl      = 30
  records  = [aws_instance.application[each.key].private_ip]
}
