variable "listener_certificate_arn" {
  type = string
  validation {
    condition     = startswith(var.listener_certificate_arn, "arn:aws:acm:us-east-1:${var.expected_account_id}:certificate/")
    error_message = "Supply the approved regional certificate."
  }
}

variable "origin_server_name" {
  type        = string
  description = "Private integration TLS hostname covered by the listener certificate."
}

resource "aws_security_group" "link" {
  name_prefix = "uio-qa-link-"
  vpc_id      = aws_vpc.qa.id
}
resource "aws_security_group" "alb" {
  name_prefix = "uio-qa-alb-"
  vpc_id      = aws_vpc.qa.id
}

resource "aws_vpc_security_group_egress_rule" "link" {
  security_group_id            = aws_security_group.link.id
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
}
resource "aws_vpc_security_group_ingress_rule" "alb" {
  security_group_id            = aws_security_group.alb.id
  referenced_security_group_id = aws_security_group.link.id
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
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

resource "aws_lb" "internal" {
  name                       = "uio-qa-session"
  internal                   = true
  load_balancer_type         = "application"
  subnets                    = [for subnet in aws_subnet.ingress : subnet.id]
  security_groups            = [aws_security_group.alb.id]
  drop_invalid_header_fields = true
}
resource "aws_lb_target_group" "facade" {
  name        = "uio-qa-facade"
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
resource "aws_lb_listener" "internal" {
  load_balancer_arn = aws_lb.internal.arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  certificate_arn   = var.listener_certificate_arn
  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.facade.arn
  }
}
resource "aws_apigatewayv2_vpc_link" "qa" {
  name               = "uio-qa-session"
  subnet_ids         = [for subnet in aws_subnet.ingress : subnet.id]
  security_group_ids = [aws_security_group.link.id]
}

# The owner-controlled API, domain, authorizer and stage belong to the retained edge.
variable "qa_api_id" {
  type        = string
  description = "Approved QA HTTP API with default endpoint disabled."
}
data "aws_apigatewayv2_api" "qa" {
  api_id = var.qa_api_id
}
resource "aws_apigatewayv2_integration" "private" {
  api_id             = data.aws_apigatewayv2_api.qa.id
  integration_type   = "HTTP_PROXY"
  integration_method = "ANY"
  integration_uri    = aws_lb_listener.internal.arn
  connection_type    = "VPC_LINK"
  connection_id      = aws_apigatewayv2_vpc_link.qa.id
  request_parameters = { "overwrite:path" = "$request.path" }
  tls_config { server_name_to_verify = var.origin_server_name }
  lifecycle {
    precondition {
      condition     = data.aws_apigatewayv2_api.qa.protocol_type == "HTTP" && data.aws_apigatewayv2_api.qa.disable_execute_api_endpoint && lookup(data.aws_apigatewayv2_api.qa.tags, "Environment", "") == "qa" && lookup(data.aws_apigatewayv2_api.qa.tags, "Project", "") == "UIO-Market-Intelligence"
      error_message = "The retained QA HTTP API must belong to this project and disable its default origin."
    }
  }
}
output "facade_target_group_arn" { value = aws_lb_target_group.facade.arn }
output "private_integration_id" { value = aws_apigatewayv2_integration.private.id }

output "facade_binding" {
  value = {
    apiVersion = "elbv2.k8s.aws/v1beta1", kind = "TargetGroupBinding"
    metadata   = { name = "accounts-access", namespace = "uio-qa" }
    spec = {
      targetGroupARN = aws_lb_target_group.facade.arn, targetType = "ip"
      serviceRef     = { name = "accounts-access", port = 8080 }
    }
  }
}
