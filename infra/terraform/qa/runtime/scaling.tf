# Cluster Autoscaler must be able to simulate the optional empty zonal groups.
locals {
  asg_tags = merge([for name, pool in local.pools : {
    for key, value in merge({
      Project                                    = "UIO-Market-Intelligence", Environment = "qa", Owner = var.owner
      Service                                    = pool.service, ManagedBy = "Terraform"
      "k8s.io/cluster-autoscaler/enabled"        = "true"
      "k8s.io/cluster-autoscaler/uio-qa-session" = "owned"
      }, pool.minimum == 0 ? {
      "k8s.io/cluster-autoscaler/node-template/label/${module.placement.pool_key}" = pool.service
      "k8s.io/cluster-autoscaler/node-template/taint/${module.placement.pool_key}" = "${pool.service}:NoSchedule"
    } : {}) : "${name}:${key}" => { pool = name, key = key, value = value }
  }]...)
}
resource "aws_autoscaling_group_tag" "pool" {
  for_each               = local.asg_tags
  autoscaling_group_name = aws_eks_node_group.pool[each.value.pool].resources[0].autoscaling_groups[0].name
  tag {
    key                 = each.value.key
    value               = each.value.value
    propagate_at_launch = false
  }
}
