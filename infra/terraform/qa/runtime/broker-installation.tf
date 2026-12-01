variable "broker_identities" {
  description = "Optional six reviewed broker owner references. Empty keeps installation unstaged; no secret values or IAM policies are managed here."
  type        = map(object({ secret_arn = string, role_arn = string }))
  default     = {}
  validation {
    condition = length(var.broker_identities) == 0 || (
      toset(keys(var.broker_identities)) == toset(keys(local.broker_members)) &&
      length(distinct([for member in values(var.broker_identities) : member.role_arn])) == 6 &&
      alltrue([for name, member in var.broker_identities :
        can(regex("^arn:aws:secretsmanager:us-east-1:${var.expected_account_id}:secret:uio/qa/${name}-[A-Za-z0-9-]+$", member.secret_arn)) &&
        can(regex("^arn:aws:iam::${var.expected_account_id}:role/[A-Za-z0-9/+=,.@_-]+$", member.role_arn)) &&
        !contains(concat(values(var.platform.roles), [var.roles.cluster, var.roles.node, var.automation.execution_role_arn, var.automation.task_role_arn]), member.role_arn)
      ])
    )
    error_message = "Stage six distinct broker roles and owner secret references, separate from application/controller roles."
  }
  validation {
    condition = length(var.broker_identities) == 0 || (
      toset(var.messaging.kafka_bootstrap_servers) == toset([for i in range(3) : "kafka-${i}-0.kafka.uio-qa-messaging.svc.cluster.local:9093"]) &&
      var.messaging.rabbitmq_studies_host == "rabbitmq.uio-qa-messaging.svc.cluster.local"
    )
    error_message = "Staged broker installation must match its exact StatefulSet discovery names."
  }
}

# Keep the ECS and NLB source ranges separate from EKS pods. Otherwise a CIDR
# NetworkPolicy grant for ECS would also admit unrelated in-cluster workloads.
resource "aws_subnet" "automation_amqps" {
  for_each                = local.zones
  vpc_id                  = aws_vpc.qa.id
  availability_zone       = each.key
  cidr_block              = cidrsubnet(var.network_cidr, 4, 12 + each.value)
  map_public_ip_on_launch = false
  tags                    = { Service = "automation-amqps" }
}
resource "aws_route_table_association" "automation_amqps" {
  for_each       = local.zones
  subnet_id      = aws_subnet.automation_amqps[each.key].id
  route_table_id = aws_route_table.private[each.key].id
}

resource "aws_eks_pod_identity_association" "broker" {
  for_each        = var.broker_identities
  cluster_name    = aws_eks_cluster.qa.name
  namespace       = "uio-qa-messaging"
  service_account = each.key
  role_arn        = each.value.role_arn
  depends_on      = [aws_eks_addon.identity]
}

# NLB is reconciled by the reviewed Kubernetes Service, not a second Terraform LB.
# Preserve the existing direct SG contract and add this explicit two-hop path.
resource "aws_security_group" "rabbitmq_endpoint" {
  name_prefix = "uio-qa-rabbitmq-endpoint-"
  vpc_id      = aws_vpc.qa.id
  tags        = { Service = "rabbitmq-endpoint" }
}

resource "aws_vpc_security_group_egress_rule" "automation_rabbitmq_endpoint" {
  security_group_id            = aws_security_group.client["automation"].id
  referenced_security_group_id = aws_security_group.rabbitmq_endpoint.id
  ip_protocol                  = "tcp"
  from_port                    = 5671
  to_port                      = 5671
}
resource "aws_vpc_security_group_ingress_rule" "rabbitmq_endpoint" {
  security_group_id            = aws_security_group.rabbitmq_endpoint.id
  referenced_security_group_id = aws_security_group.client["automation"].id
  ip_protocol                  = "tcp"
  from_port                    = 5671
  to_port                      = 5671
}
resource "aws_vpc_security_group_egress_rule" "rabbitmq_endpoint_workers" {
  security_group_id            = aws_security_group.rabbitmq_endpoint.id
  referenced_security_group_id = aws_security_group.client["platform"].id
  ip_protocol                  = "tcp"
  from_port                    = 5671
  to_port                      = 5671
}
resource "aws_vpc_security_group_ingress_rule" "rabbitmq_endpoint_workers" {
  security_group_id            = aws_security_group.client["platform"].id
  referenced_security_group_id = aws_security_group.rabbitmq_endpoint.id
  ip_protocol                  = "tcp"
  from_port                    = 5671
  to_port                      = 5671
}

output "broker_installation_references" {
  description = "Nonsecret renderer inputs; add a stable reviewed cluster_id outside state. No DNS record or broker is installed."
  value = {
    account            = var.expected_account_id
    network_cidr       = var.network_cidr
    automation_host    = var.messaging.rabbitmq_automation_host
    automation_cidrs   = [for subnet in aws_subnet.automation_amqps : subnet.cidr_block]
    nlb_security_group = aws_security_group.rabbitmq_endpoint.id
    subnets            = [for subnet in aws_subnet.automation_amqps : subnet.id]
    members = { for name, member in var.broker_identities : name => merge(member, {
      zone = local.broker_members[name].nodeSelector["topology.kubernetes.io/zone"]
    }) }
  }
}
