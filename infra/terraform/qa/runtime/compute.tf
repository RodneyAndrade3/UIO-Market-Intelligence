variable "app_digests" {
  type = map(string)
  validation {
    condition     = alltrue([for digest in values(var.app_digests) : can(regex("^sha256:[0-9a-f]{64}$", digest))]) && length(distinct(values(var.app_digests))) == 2
    error_message = "Use two distinct registry manifest digests for the independently built applications."
  }
}

module "placement" {
  source                = "../../modules/application-placement"
  images                = { for service, digest in var.app_digests : service => "${var.expected_account_id}.dkr.ecr.us-east-1.amazonaws.com/uio/qa/${service}@${digest}" }
  messaging_environment = local.studies_messaging_environment
  qa_stage              = var.qa_stage
}

variable "roles" {
  type = object({ cluster = string, node = string, bastion_profile = string })
  validation {
    condition     = alltrue([for arn in [var.roles.cluster, var.roles.node] : startswith(arn, "arn:aws:iam::${var.expected_account_id}:role/")]) && var.roles.node != var.roles.cluster
    error_message = "Supply distinct reviewed cluster and node roles in QA."
  }
}

variable "eks_version" {
  default     = "1.35"
  type        = string
  description = "Exact Kubernetes minor still in standard EKS support at session start."
  validation {
    condition     = can(regex("^1\\.[0-9]{2}$", var.eks_version))
    error_message = "Supply the reviewed EKS minor."
  }
}

variable "bastion_ami" {
  type        = string
  description = "Reviewed regional x86_64 AMI with a patched SSM agent."
}

locals {
  pools = merge([
    for service in ["accounts-access", "studies", "platform"] : {
      for zone, index in local.zones : "${service}-${substr(zone, -1, 1)}" => {
        service = service, zone = zone, application = service != "platform"
        minimum = service == "platform" || index < 2 ? 1 : 0
      }
    }
  ]...)
}

resource "aws_eks_cluster" "qa" {
  name     = "uio-qa-session"
  role_arn = var.roles.cluster
  version  = var.eks_version
  vpc_config {
    subnet_ids              = local.private_subnets
    endpoint_public_access  = false
    endpoint_private_access = true
  }
  access_config {
    authentication_mode = "API"
  }
  enabled_cluster_log_types = ["api", "audit", "authenticator"]
  upgrade_policy {
    support_type = "STANDARD"
  }
}

resource "aws_security_group" "client" {
  for_each    = toset(concat(["accounts-access", "studies", "platform", "bastion"], var.qa_stage == "full" ? ["automation"] : []))
  name_prefix = "uio-qa-${each.key}-"
  vpc_id      = aws_vpc.qa.id
  tags        = { Service = each.key }
}

resource "aws_vpc_security_group_egress_rule" "https" {
  for_each          = aws_security_group.client
  security_group_id = each.value.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}

resource "aws_vpc_security_group_ingress_rule" "bastion_api" {
  security_group_id            = aws_eks_cluster.qa.vpc_config[0].cluster_security_group_id
  referenced_security_group_id = aws_security_group.client["bastion"].id
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
}

resource "aws_launch_template" "worker" {
  for_each               = toset(["accounts-access", "studies", "platform"])
  name_prefix            = "uio-qa-${each.key}-"
  vpc_security_group_ids = [aws_eks_cluster.qa.vpc_config[0].cluster_security_group_id, aws_security_group.client[each.key].id]
  metadata_options {
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
  }
  block_device_mappings {
    device_name = "/dev/xvda"
    ebs {
      encrypted             = true
      volume_size           = 20
      volume_type           = "gp3"
      delete_on_termination = true
    }
  }
  dynamic "tag_specifications" {
    for_each = ["instance", "volume"]
    content {
      resource_type = tag_specifications.value
      tags          = { Project = "UIO-Market-Intelligence", Environment = "qa", Service = each.key, ManagedBy = "Terraform", Owner = var.owner }
    }
  }
}

resource "aws_eks_node_group" "pool" {
  for_each        = local.pools
  cluster_name    = aws_eks_cluster.qa.name
  node_group_name = each.key
  node_role_arn   = var.roles.node
  subnet_ids      = [aws_subnet.private[each.value.zone].id]
  instance_types  = ["t3.medium"]
  ami_type        = "AL2023_x86_64_STANDARD"
  labels          = { (module.placement.pool_key) = each.value.service }
  tags            = { Service = each.value.service }
  dynamic "taint" {
    for_each = each.value.application ? [each.value.service] : []
    content {
      key    = module.placement.pool_key
      value  = taint.value
      effect = "NO_SCHEDULE"
    }
  }
  launch_template {
    id      = aws_launch_template.worker[each.value.service].id
    version = aws_launch_template.worker[each.value.service].latest_version
  }
  scaling_config {
    min_size     = each.value.minimum
    desired_size = each.value.minimum
    max_size     = 1
  }
  lifecycle {
    ignore_changes = [scaling_config[0].desired_size]
  }
  depends_on = [aws_route_table_association.private]
}

resource "aws_instance" "bastion" {
  ami                         = var.bastion_ami
  instance_type               = "t3.micro"
  subnet_id                   = aws_subnet.private["us-east-1a"].id
  associate_public_ip_address = false
  iam_instance_profile        = var.roles.bastion_profile
  vpc_security_group_ids      = [aws_security_group.client["bastion"].id]
  metadata_options { http_tokens = "required" }
  root_block_device {
    encrypted   = true
    volume_type = "gp3"
    volume_size = 8
  }
  tags        = { Service = "bastion" }
  volume_tags = { Service = "bastion" }
}

output "application_deployments" { value = module.placement.deployments }
output "application_services_and_scaling" { value = module.placement.support }
