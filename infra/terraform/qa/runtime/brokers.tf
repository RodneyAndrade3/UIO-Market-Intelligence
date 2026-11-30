# Storage and placement contract for the proposed self-managed alternative.
# This root does not install unapproved broker software or claim quorum.
locals {
  broker_members = merge([for broker in ["kafka", "rabbitmq"] : {
    for zone, index in local.zones : "${broker}-${index}" => {
      nodeSelector = { (module.placement.pool_key) = "platform", "topology.kubernetes.io/zone" = zone }
      claim = {
        apiVersion = "v1", kind = "PersistentVolumeClaim"
        metadata   = { name = "${broker}-${index}", namespace = "uio-qa-messaging" }
        spec = {
          storageClassName = "uio-qa-broker"
          accessModes      = ["ReadWriteOnce"]
          resources        = { requests = { storage = "20Gi" } }
        }
      }
    }
  }]...)
}
output "broker_members" { value = local.broker_members }
output "broker_storage_class" {
  value = {
    apiVersion    = "storage.k8s.io/v1", kind = "StorageClass", metadata = { name = "uio-qa-broker" }
    provisioner   = "ebs.csi.aws.com", volumeBindingMode = "WaitForFirstConsumer"
    reclaimPolicy = "Retain", parameters = { type = "gp3", encrypted = "true" }
  }
}
