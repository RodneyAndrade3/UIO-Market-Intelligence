variable "application_secrets" {
  description = "One reviewed Secrets Manager JSON bundle per owner. Values remain outside Terraform."
  type        = map(string)
  validation {
    condition = toset(keys(var.application_secrets)) == toset(["accounts-access", "studies"]) && length(distinct(values(var.application_secrets))) == 2 && alltrue([
      for name, arn in var.application_secrets : startswith(arn, "arn:aws:secretsmanager:us-east-1:${var.expected_account_id}:secret:uio/qa/${name}-")
    ])
    error_message = "Reference the distinct QA secret bundle for each application."
  }
}

locals {
  namespace = { apiVersion = "v1", kind = "Namespace", metadata = {
    name = "uio-qa", labels = { "pod-security.kubernetes.io/enforce" = "restricted", "pod-security.kubernetes.io/enforce-version" = "v1.35" }
  } }
  workload_accounts = { for name in keys(var.application_secrets) : name => {
    apiVersion                   = "v1", kind = "ServiceAccount"
    metadata                     = { name = name, namespace = "uio-qa" }
    automountServiceAccountToken = false
  } }
  secret_providers = { for name, arn in var.application_secrets : name => {
    apiVersion = "secrets-store.csi.x-k8s.io/v1", kind = "SecretProviderClass"
    metadata   = { name = name, namespace = "uio-qa" }
    spec = { provider = "aws", parameters = {
      region = "us-east-1", usePodIdentity = "true"
      objects = yamlencode([{
        objectName = arn, objectType = "secretsmanager"
        jmesPath = [for key, file in merge({ application = "application.yaml", tlsCert = "tls.crt", tlsKey = "tls.key", caCert = "ca.crt", rdsCa = "rds-ca.crt" }, name == "studies" && var.qa_stage == "full" ? { for key, entry in local.messaging_files : key => entry.encoded } : {}) : {
          path = key, objectAlias = file, filePermission = "0440"
        }]
      }])
    } }
  } }
  dns_rule = {
    to    = [{ namespaceSelector = { matchLabels = { "kubernetes.io/metadata.name" = "kube-system" } }, podSelector = { matchLabels = { "k8s-app" = "kube-dns" } } }]
    ports = [{ protocol = "UDP", port = 53 }, { protocol = "TCP", port = 53 }]
  }
  network_policies = {
    deny = {
      apiVersion = "networking.k8s.io/v1", kind = "NetworkPolicy", metadata = { name = "default-deny", namespace = "uio-qa" }
      spec       = { podSelector = {}, policyTypes = ["Ingress", "Egress"] }
    }
    accounts = {
      apiVersion = "networking.k8s.io/v1", kind = "NetworkPolicy", metadata = { name = "accounts-access", namespace = "uio-qa" }
      spec = {
        podSelector = { matchLabels = { app = "accounts-access" } }, policyTypes = ["Ingress", "Egress"]
        ingress     = [{ from = [for subnet in aws_subnet.ingress : { ipBlock = { cidr = subnet.cidr_block } }], ports = [{ protocol = "TCP", port = 8080 }] }]
        egress = [
          local.dns_rule,
          { to = [{ podSelector = { matchLabels = { app = "studies" } } }], ports = [{ protocol = "TCP", port = 9091 }] },
          { to = [for subnet in aws_subnet.database : { ipBlock = { cidr = subnet.cidr_block } }], ports = [{ protocol = "TCP", port = 5432 }] },
          { to = [{ ipBlock = { cidr = "0.0.0.0/0", except = ["10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16"] } }], ports = [{ protocol = "TCP", port = 443 }] }
        ]
      }
    }
    studies = {
      apiVersion = "networking.k8s.io/v1", kind = "NetworkPolicy", metadata = { name = "studies", namespace = "uio-qa" }
      spec = {
        podSelector = { matchLabels = { app = "studies" } }, policyTypes = ["Ingress", "Egress"]
        ingress     = [{ from = [{ podSelector = { matchLabels = { app = "accounts-access" } } }], ports = [{ protocol = "TCP", port = 9091 }] }]
        egress = concat([
          local.dns_rule,
          { to = [for subnet in aws_subnet.database : { ipBlock = { cidr = subnet.cidr_block } }], ports = [{ protocol = "TCP", port = 5432 }] }
          ], var.qa_stage == "full" ? [
          { to = [{ namespaceSelector = { matchLabels = { "kubernetes.io/metadata.name" = "uio-qa-messaging" } }, podSelector = { matchLabels = { app = "kafka" } } }], ports = [{ protocol = "TCP", port = 9093 }] },
          { to = [{ namespaceSelector = { matchLabels = { "kubernetes.io/metadata.name" = "uio-qa-messaging" } }, podSelector = { matchLabels = { app = "rabbitmq" } } }], ports = [{ protocol = "TCP", port = 5671 }] }
        ] : [])
      }
    }
  }
}

output "workload_prerequisites" {
  value = { namespace = local.namespace, service_accounts = local.workload_accounts, secrets = local.secret_providers, policies = local.network_policies }
}
