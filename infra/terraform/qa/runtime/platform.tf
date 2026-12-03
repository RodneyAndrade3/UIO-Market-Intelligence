variable "platform" {
  description = "Reviewed Pod Identity roles and exact EKS add-on versions. Roles are provided by the lab owner."
  type = object({
    roles    = map(string)
    versions = map(string)
  })
  validation {
    condition = var.eks_version == "1.35" && toset(keys(var.platform.roles)) == toset(concat(["cni", "load-balancer", "autoscaler", "accounts-access", "studies"], var.qa_stage == "full" ? ["ebs"] : [])) && length(distinct(values(var.platform.roles))) == (var.qa_stage == "full" ? 6 : 5) && alltrue([
      for role in values(var.platform.roles) : startswith(role, "arn:aws:iam::${var.expected_account_id}:role/")
      ]) && toset(keys(var.platform.versions)) == toset(concat(["vpc-cni", "eks-pod-identity-agent", "coredns", "kube-proxy"], var.qa_stage == "full" ? ["aws-ebs-csi-driver"] : [])) && alltrue([
      for version in values(var.platform.versions) : can(regex("^v[0-9]+\\.[0-9]+\\.[0-9]+-eksbuild\\.[0-9]+$", version))
    ])
    error_message = "Provide distinct stage-scoped QA roles and exact add-on versions. Partial excludes the broker-only EBS driver and role."
  }
}

locals {
  identities = {
    cni             = { namespace = "kube-system", account = "aws-node" }
    ebs             = { namespace = "kube-system", account = "ebs-csi-controller-sa" }
    load-balancer   = { namespace = "kube-system", account = "aws-load-balancer-controller" }
    autoscaler      = { namespace = "kube-system", account = "cluster-autoscaler" }
    accounts-access = { namespace = "uio-qa", account = "accounts-access" }
    studies         = { namespace = "uio-qa", account = "studies" }
  }
}

resource "aws_eks_addon" "identity" {
  cluster_name  = aws_eks_cluster.qa.name
  addon_name    = "eks-pod-identity-agent"
  addon_version = var.platform.versions["eks-pod-identity-agent"]
  configuration_values = jsonencode({
    tolerations = [{ operator = "Exists" }]
  })
}

resource "aws_eks_addon" "cni" {
  cluster_name                = aws_eks_cluster.qa.name
  addon_name                  = "vpc-cni"
  addon_version               = var.platform.versions["vpc-cni"]
  resolve_conflicts_on_create = "OVERWRITE"
  configuration_values = jsonencode({
    enableNetworkPolicy = "true"
    env                 = { NETWORK_POLICY_ENFORCING_MODE = "strict" }
  })
  pod_identity_association {
    role_arn        = var.platform.roles["cni"]
    service_account = "aws-node"
  }
  depends_on = [aws_eks_addon.identity]
}

resource "aws_eks_addon" "runtime" {
  for_each                    = toset(concat(["coredns", "kube-proxy"], var.qa_stage == "full" ? ["aws-ebs-csi-driver"] : []))
  cluster_name                = aws_eks_cluster.qa.name
  addon_name                  = each.key
  addon_version               = var.platform.versions[each.key]
  resolve_conflicts_on_create = "OVERWRITE"
  dynamic "pod_identity_association" {
    for_each = each.key == "aws-ebs-csi-driver" ? [true] : []
    content {
      role_arn        = var.platform.roles["ebs"]
      service_account = "ebs-csi-controller-sa"
    }
  }
  depends_on = [aws_eks_node_group.pool, aws_eks_addon.identity]
}

resource "aws_eks_pod_identity_association" "workload" {
  for_each        = { for key, identity in local.identities : key => identity if !contains(["cni", "ebs"], key) }
  cluster_name    = aws_eks_cluster.qa.name
  namespace       = each.value.namespace
  service_account = each.value.account
  role_arn        = var.platform.roles[each.key]
  depends_on      = [aws_eks_addon.identity]
}

output "platform_identity_requirements" {
  value = { for key, identity in local.identities : key => identity if var.qa_stage == "full" || key != "ebs" }
}
