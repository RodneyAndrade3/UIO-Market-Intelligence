variable "images" {
  type = map(string)
  validation {
    condition = toset(keys(var.images)) == toset(["accounts-access", "studies"]) && alltrue([
      for service, image in var.images : can(regex("/uio/qa/${service}@sha256:[0-9a-f]{64}$", image))
    ])
    error_message = "Supply the separate immutable QA repository digest for each service."
  }
}

locals {
  pool_key = "uio.example/service"
  labels   = { for service in keys(var.images) : service => { app = service, tier = "application" } }
  deployments = { for service, image in var.images : service => {
    apiVersion = "apps/v1"
    kind       = "Deployment"
    metadata   = { name = service, namespace = "uio-qa" }
    spec = {
      replicas = 2
      selector = { matchLabels = local.labels[service] }
      strategy = { type = "RollingUpdate", rollingUpdate = { maxUnavailable = 1, maxSurge = 0 } }
      template = {
        metadata = { labels = local.labels[service] }
        spec = {
          serviceAccountName           = service
          automountServiceAccountToken = false
          nodeSelector                 = { (local.pool_key) = service }
          tolerations                  = [{ key = local.pool_key, operator = "Equal", value = service, effect = "NoSchedule" }]
          affinity = { podAntiAffinity = { requiredDuringSchedulingIgnoredDuringExecution = [{
            topologyKey = "kubernetes.io/hostname", labelSelector = { matchLabels = { tier = "application" } }
          }] } }
          topologySpreadConstraints = [{
            maxSkew           = 1, minDomains = 2, topologyKey = "topology.kubernetes.io/zone"
            whenUnsatisfiable = "DoNotSchedule", labelSelector = { matchLabels = local.labels[service] }
          }]
          securityContext = { runAsNonRoot = true, runAsUser = 10001, runAsGroup = 10001, fsGroup = 10001, seccompProfile = { type = "RuntimeDefault" } }
          containers = [{
            name = service, image = image
            env = [
              { name = "UIO_ENVIRONMENT", value = "qa" },
              { name = "SPRING_CONFIG_ADDITIONAL_LOCATION", value = "file:/run/uio-tls/application.yaml" },
              { name = "SERVICE_CERTIFICATE", value = "/run/uio-tls/tls.crt" },
              { name = "SERVICE_PRIVATE_KEY", value = "/run/uio-tls/tls.key" },
              { name = "SERVICE_TRUST_CERTIFICATE", value = "/run/uio-tls/ca.crt" }
            ]
            # The reviewed application.yaml enables facade HTTPS and DB verify-full.
            readinessProbe  = { httpGet = { path = "/actuator/health/readiness", port = 8080, scheme = service == "accounts-access" ? "HTTPS" : "HTTP" } }
            livenessProbe   = { httpGet = { path = "/actuator/health/liveness", port = 8080, scheme = service == "accounts-access" ? "HTTPS" : "HTTP" } }
            startupProbe    = { httpGet = { path = "/actuator/health/liveness", port = 8080, scheme = service == "accounts-access" ? "HTTPS" : "HTTP" }, periodSeconds = 5, failureThreshold = 36 }
            securityContext = { allowPrivilegeEscalation = false, readOnlyRootFilesystem = true, capabilities = { drop = ["ALL"] } }
            resources       = { requests = { cpu = "500m", memory = "768Mi" }, limits = { cpu = "1500m", memory = "1536Mi" } }
            volumeMounts    = [{ name = "tls", mountPath = "/run/uio-tls", readOnly = true }, { name = "tmp", mountPath = "/tmp", readOnly = false }]
          }]
          volumes = [{ name = "tls", csi = { driver = "secrets-store.csi.k8s.io", readOnly = true, volumeAttributes = { secretProviderClass = service } } }, { name = "tmp", emptyDir = { sizeLimit = "256Mi" } }]
        }
      }
    }
  } }
}

output "pool_key" { value = local.pool_key }
output "deployments" { value = local.deployments }

output "support" {
  value = { for service, labels in local.labels : service => {
    service = {
      apiVersion = "v1", kind = "Service", metadata = { name = service, namespace = "uio-qa" }
      spec       = { type = "ClusterIP", selector = labels, ports = [{ port = service == "studies" ? 9091 : 8080, protocol = "TCP" }] }
    }
    disruption_budget = {
      apiVersion = "policy/v1", kind = "PodDisruptionBudget", metadata = { name = service, namespace = "uio-qa" }
      spec       = { minAvailable = 1, selector = { matchLabels = labels } }
    }
    autoscaler = {
      apiVersion = "autoscaling/v2", kind = "HorizontalPodAutoscaler", metadata = { name = service, namespace = "uio-qa" }
      spec = {
        scaleTargetRef = { apiVersion = "apps/v1", kind = "Deployment", name = service }
        minReplicas    = 2, maxReplicas = 3
        metrics        = [{ type = "Resource", resource = { name = "cpu", target = { type = "Utilization", averageUtilization = 65 } } }]
      }
    }
  } }
}
