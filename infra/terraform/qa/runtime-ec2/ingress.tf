variable "listener_certificate_arn" {
  type    = string
  default = null
  validation {
    condition     = var.listener_certificate_arn == null ? var.qa_public_hostname == null : var.enable_application_release && var.qa_public_hostname != null && startswith(var.listener_certificate_arn, "arn:aws:acm:us-east-1:${var.expected_account_id}:certificate/")
    error_message = "Supply the approved certificate covering the public QA domain."
  }
}
variable "qa_public_hostname" {
  type        = string
  default     = null
  description = "Approved public QA hostname, externally mapped to the ALB DNS name, never an ALB IP."
  validation {
    condition     = var.qa_public_hostname == null ? true : can(regex("^[a-z0-9][a-z0-9.-]*\\.[a-z]{2,}$", var.qa_public_hostname)) && !endswith(var.qa_public_hostname, ".internal")
    error_message = "Supply the approved public QA hostname, without a scheme or path."
  }
}
locals { https_enabled = var.enable_application_release && var.qa_public_hostname != null && var.listener_certificate_arn != null }
resource "aws_security_group" "alb" {
  name_prefix = "uio-qa-alb-"
  vpc_id      = aws_vpc.qa.id
}
resource "aws_vpc_security_group_ingress_rule" "https_entry" {
  count             = local.https_enabled ? 1 : 0
  security_group_id = aws_security_group.alb.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}
resource "aws_vpc_security_group_egress_rule" "target" {
  security_group_id            = aws_security_group.alb.id
  referenced_security_group_id = aws_security_group.client["accounts-access"].id
  ip_protocol                  = "tcp"
  from_port                    = 8080
  to_port                      = 8080
}
resource "aws_vpc_security_group_ingress_rule" "facade" {
  security_group_id            = aws_security_group.client["accounts-access"].id
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = 8080
  to_port                      = 8080
}
resource "aws_lb" "facade" {
  name                       = "uio-qa-ec2-alb"
  internal                   = false
  load_balancer_type         = "application"
  ip_address_type            = "ipv4"
  subnets                    = [for subnet in aws_subnet.public : subnet.id]
  security_groups            = [aws_security_group.alb.id]
  drop_invalid_header_fields = true
  depends_on                 = [aws_route_table_association.public]
}
resource "aws_lb_target_group" "facade" {
  name        = "uio-qa-ec2-facade"
  port        = 8080
  protocol    = "HTTPS"
  vpc_id      = aws_vpc.qa.id
  target_type = "ip"
  health_check {
    protocol = "HTTPS"
    path     = "/actuator/health/readiness"
    matcher  = "200"
  }
}
resource "aws_lb_listener" "https" {
  count             = local.https_enabled ? 1 : 0
  load_balancer_arn = aws_lb.facade.arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  certificate_arn   = var.listener_certificate_arn
  default_action {
    type = "fixed-response"
    fixed_response {
      content_type = "text/plain"
      status_code  = "404"
    }
  }
}
# MS-01 still verifies JWT issuer/JWKS/audience/provider session and account roles.
# Expose only the accepted partial API routes; health, callbacks and MS-02 stay private.
locals {
  api_routes = merge(
    {
      account = { priority = 10, method = "GET", path = "/api/v1/account" }
      study   = { priority = 20, method = "POST", path = "/api/v1/studies" }
    },
    var.enable_commercial_services ? {
      list_studies                        = { priority = 30, method = "GET", path = "/api/v1/studies" }
      enroll                              = { priority = 40, method = "POST", path = "/api/v1/account/enrollment" }
      geo_get_scope                       = { priority = 50, method = "GET", path = "/api/v1/studies/*/geography/scope" }
      geo_post_discoveries                = { priority = 60, method = "POST", path = "/api/v1/studies/*/geography/discoveries" }
      geo_get_discoveries_item            = { priority = 70, method = "GET", path = "/api/v1/studies/*/geography/discoveries/*" }
      geo_get_establishments              = { priority = 80, method = "GET", path = "/api/v1/studies/*/geography/establishments" }
      geo_get_establishments_item         = { priority = 90, method = "GET", path = "/api/v1/studies/*/geography/establishments/*" }
      geo_post_establishments             = { priority = 100, method = "POST", path = "/api/v1/studies/*/geography/establishments" }
      geo_post_establishments_reviews     = { priority = 110, method = "POST", path = "/api/v1/studies/*/geography/establishments/*/reviews" }
      evidence_put_sources_item           = { priority = 120, method = "PUT", path = "/api/v1/studies/*/evidence/sources/*" }
      evidence_put_sources_rights         = { priority = 130, method = "PUT", path = "/api/v1/studies/*/evidence/sources/*/rights" }
      evidence_put_items_item             = { priority = 140, method = "PUT", path = "/api/v1/studies/*/evidence/items/*" }
      evidence_get_items                  = { priority = 150, method = "GET", path = "/api/v1/studies/*/evidence/items" }
      evidence_get_items_item             = { priority = 160, method = "GET", path = "/api/v1/studies/*/evidence/items/*" }
      evidence_post_items_review          = { priority = 170, method = "POST", path = "/api/v1/studies/*/evidence/items/*/review" }
      evidence_put_imports_item           = { priority = 180, method = "PUT", path = "/api/v1/studies/*/evidence/imports/*" }
      evidence_get_imports_item           = { priority = 190, method = "GET", path = "/api/v1/studies/*/evidence/imports/*" }
      evidence_post_imports_confirm       = { priority = 200, method = "POST", path = "/api/v1/studies/*/evidence/imports/*/confirm" }
      evidence_put_publications_item      = { priority = 210, method = "PUT", path = "/api/v1/studies/*/evidence/publications/*" }
      evidence_get_publications_item      = { priority = 220, method = "GET", path = "/api/v1/studies/*/evidence/publications/*" }
      evidence_post_publications_dispatch = { priority = 230, method = "POST", path = "/api/v1/studies/*/evidence/publications/*/dispatch" }
    } : {},
    var.enable_commercial_services ? {
      prices    = { priority = 240, method = "GET", path = "/api/v1/studies/*/prices" }
      compare   = { priority = 250, method = "GET", path = "/api/v1/studies/*/prices/compare" }
      suppliers = { priority = 260, method = "GET", path = "/api/v1/studies/*/suppliers" }
      supplier  = { priority = 270, method = "GET", path = "/api/v1/studies/*/suppliers/*" }
    } : {},
    var.enable_surveys ? {
      survey_list     = { priority = 280, method = "GET", path = "/api/v1/studies/*/surveys" }
      survey_create   = { priority = 290, method = "POST", path = "/api/v1/studies/*/surveys" }
      survey_detail   = { priority = 320, method = "GET", path = "/api/v1/studies/*/surveys/*" }
      survey_summary  = { priority = 330, method = "GET", path = "/api/v1/studies/*/surveys/*/summary" }
      survey_edit     = { priority = 340, method = "POST", path = "/api/v1/studies/*/surveys/*/edit" }
      survey_approve  = { priority = 350, method = "POST", path = "/api/v1/studies/*/surveys/*/approve" }
      survey_publish  = { priority = 360, method = "POST", path = "/api/v1/studies/*/surveys/*/publish" }
      survey_close    = { priority = 370, method = "POST", path = "/api/v1/studies/*/surveys/*/close" }
      survey_revoke   = { priority = 380, method = "POST", path = "/api/v1/studies/*/surveys/*/revoke" }
      public_form     = { priority = 300, method = "POST", path = "/api/v1/public/surveys/form" }
      public_response = { priority = 310, method = "POST", path = "/api/v1/public/surveys/responses" }
    } : {},
    var.enable_ten_services ? {
      gap_assess      = { priority = 390, method = "POST", path = "/api/v1/studies/*/analysis/gaps/assess" }
      gap_read        = { priority = 400, method = "GET", path = "/api/v1/studies/*/analysis/gaps" }
      gap_decisions   = { priority = 410, method = "POST", path = "/api/v1/studies/*/analysis/gaps/decisions" }
      report_create   = { priority = 420, method = "POST", path = "/api/v1/studies/*/reports" }
      report_last     = { priority = 430, method = "GET", path = "/api/v1/studies/*/reports/last" }
      report_version  = { priority = 440, method = "GET", path = "/api/v1/studies/*/reports/*/versions/*" }
      report_edit     = { priority = 450, method = "POST", path = "/api/v1/studies/*/reports/*/edit" }
      report_review   = { priority = 460, method = "POST", path = "/api/v1/studies/*/reports/*/review" }
      report_export   = { priority = 470, method = "POST", path = "/api/v1/studies/*/reports/*/export" }
      report_download = { priority = 480, method = "POST", path = "/api/v1/studies/*/reports/*/download" }
      report_revoke   = { priority = 490, method = "POST", path = "/api/v1/studies/*/reports/*/revoke" }
      audit_access    = { priority = 500, method = "GET", path = "/api/v1/audit/access" }
      audit_event     = { priority = 510, method = "GET", path = "/api/v1/audit/events/*" }
    } : {},
  )
}
resource "aws_lb_listener_rule" "api" {
  for_each     = local.https_enabled ? local.api_routes : {}
  listener_arn = aws_lb_listener.https[0].arn
  priority     = each.value.priority
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.facade.arn
  }
  condition {
    host_header { values = [var.qa_public_hostname] }
  }
  condition {
    path_pattern { values = [each.value.path] }
  }
  condition {
    http_request_method { values = [each.value.method] }
  }
}
resource "aws_lb_target_group_attachment" "facade" {
  target_group_arn = aws_lb_target_group.facade.arn
  target_id        = aws_instance.application["accounts-access"].private_ip
  port             = 8080
}
output "qa_entry" {
  description = "Deliver dns_target for the DNS 1 QA field. Keep this ALB to retain its DNS name; it is not a static IPv4 address."
  value = {
    hostname      = var.qa_public_hostname, url = local.https_enabled ? "https://${var.qa_public_hostname}" : null
    dns_target    = aws_lb.facade.dns_name, dns_record = "CNAME"
    alias_zone_id = aws_lb.facade.zone_id
    https_enabled = local.https_enabled
  }
}
output "facade_target_group_arn" { value = aws_lb_target_group.facade.arn }
