variable "listener_certificate_arn" {
  type = string
  validation {
    condition     = startswith(var.listener_certificate_arn, "arn:aws:acm:us-east-1:${var.expected_account_id}:certificate/")
    error_message = "Supply the approved certificate covering the public QA domain."
  }
}
variable "qa_public_hostname" {
  type        = string
  description = "Approved public QA hostname, externally mapped to the ALB DNS name, never an ALB IP."
  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9.-]*\\.[a-z]{2,}$", var.qa_public_hostname)) && !endswith(var.qa_public_hostname, ".internal")
    error_message = "Supply the approved public QA hostname, without a scheme or path."
  }
}
resource "aws_security_group" "alb" {
  name_prefix = "uio-qa-alb-"
  vpc_id      = aws_vpc.qa.id
}
resource "aws_vpc_security_group_ingress_rule" "https_entry" {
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
resource "aws_lb_listener_rule" "api" {
  for_each     = { account = { priority = 10, method = "GET", path = "/api/v1/account" }, study = { priority = 20, method = "POST", path = "/api/v1/studies" } }
  listener_arn = aws_lb_listener.https.arn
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
    hostname      = var.qa_public_hostname, url = "https://${var.qa_public_hostname}"
    dns_target    = aws_lb.facade.dns_name, dns_record = "CNAME"
    alias_zone_id = aws_lb.facade.zone_id
  }
}
output "facade_target_group_arn" { value = aws_lb_target_group.facade.arn }
