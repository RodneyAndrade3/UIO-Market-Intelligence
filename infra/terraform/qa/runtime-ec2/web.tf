variable "enable_verified_email_registration" {
  type        = bool
  default     = false
  nullable    = false
  description = "Allow confirmed Supabase email identities to enroll as study owners in HTTPS QA."
  validation {
    condition     = !var.enable_verified_email_registration || (var.enable_web_nginx && local.https_enabled)
    error_message = "Verified email registration requires the HTTPS web client."
  }
}

variable "enable_web_nginx" {
  type        = bool
  default     = false
  nullable    = false
  description = "Expose the static QA release on the existing seven-service HTTPS hostname."
  validation {
    condition     = !var.enable_web_nginx || (var.enable_surveys && local.https_enabled && length(local.api_routes) == 38)
    error_message = "QA web requires the seven-service gateway and its public HTTPS listener."
  }
}

locals {
  web_paths = var.enable_web_nginx ? toset(["/", "/index.html", "/access/invite", "/access/confirmed", "/access/callback", "/assets/*", "/ocr/*"]) : toset([])
}

resource "aws_vpc_security_group_egress_rule" "web" {
  count                        = var.enable_web_nginx ? 1 : 0
  security_group_id            = aws_security_group.alb.id
  referenced_security_group_id = aws_security_group.client["accounts-access"].id
  ip_protocol                  = "tcp"
  from_port                    = 8088
  to_port                      = 8088
}
resource "aws_vpc_security_group_ingress_rule" "web" {
  count                        = var.enable_web_nginx ? 1 : 0
  security_group_id            = aws_security_group.client["accounts-access"].id
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = 8088
  to_port                      = 8088
}

resource "aws_lb_target_group" "web" {
  count       = var.enable_web_nginx ? 1 : 0
  name        = "uio-qa-ec2-web"
  port        = 8088
  protocol    = "HTTP"
  vpc_id      = aws_vpc.qa.id
  target_type = "ip"
  health_check {
    protocol = "HTTP"
    path     = "/_qa_web_health"
    matcher  = "200"
  }
}
resource "aws_lb_target_group_attachment" "web" {
  count            = var.enable_web_nginx ? 1 : 0
  target_group_arn = aws_lb_target_group.web[0].arn
  target_id        = aws_instance.application["accounts-access"].private_ip
  port             = 8088
}

# Each rule matches one host, two methods and one path.
resource "aws_lb_listener_rule" "web" {
  for_each     = local.https_enabled ? local.web_paths : toset([])
  listener_arn = aws_lb_listener.https[0].arn
  priority     = 500 + index(sort(tolist(local.web_paths)), each.key)
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.web[0].arn
  }
  condition {
    host_header { values = [var.qa_public_hostname] }
  }
  condition {
    path_pattern { values = [each.key] }
  }
  condition {
    http_request_method { values = ["GET", "HEAD"] }
  }
}
output "web_target_group_arn" { value = one(aws_lb_target_group.web[*].arn) }
