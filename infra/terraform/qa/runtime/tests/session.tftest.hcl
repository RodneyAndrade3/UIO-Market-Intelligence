mock_provider "aws" {}

run "private_broker_endpoint" {
  command = plan
  override_resource {
    target          = aws_subnet.automation_amqps["us-east-1a"]
    override_during = plan
    values          = { id = "subnet-aaa" }
  }
  override_resource {
    target          = aws_subnet.automation_amqps["us-east-1b"]
    override_during = plan
    values          = { id = "subnet-bbb" }
  }
  override_resource {
    target          = aws_subnet.automation_amqps["us-east-1c"]
    override_during = plan
    values          = { id = "subnet-ccc" }
  }
  override_resource {
    target          = aws_security_group.client["automation"]
    override_during = plan
    values          = { id = "sg-00000000000000001" }
  }
  override_resource {
    target          = aws_security_group.client["platform"]
    override_during = plan
    values          = { id = "sg-00000000000000002" }
  }
  override_resource {
    target          = aws_security_group.rabbitmq_endpoint
    override_during = plan
    values          = { id = "sg-00000000000000003" }
  }
  assert {
    condition = (
      toset(aws_ecs_service.automation.network_configuration[0].subnets) == toset([for subnet in aws_subnet.automation_amqps : subnet.id]) &&
      alltrue([for zone, index in local.zones : aws_subnet.automation_amqps[zone].cidr_block == cidrsubnet(var.network_cidr, 4, 12 + index)]) &&
      alltrue([for subnet in aws_subnet.automation_amqps : !contains([for worker in aws_subnet.private : worker.cidr_block], subnet.cidr_block)]) &&
      alltrue([for subnet in aws_subnet.automation_amqps : !subnet.map_public_ip_on_launch])
    )
    error_message = "ECS and NLB must use private automation subnets disjoint from EKS pod source ranges."
  }
  assert {
    condition = alltrue([
      for rule in [aws_vpc_security_group_egress_rule.automation_rabbitmq_endpoint, aws_vpc_security_group_ingress_rule.rabbitmq_endpoint,
      aws_vpc_security_group_egress_rule.rabbitmq_endpoint_workers, aws_vpc_security_group_ingress_rule.rabbitmq_endpoint_workers] :
      rule.from_port == 5671 && rule.to_port == 5671 && rule.ip_protocol == "tcp" && rule.cidr_ipv4 == null && rule.cidr_ipv6 == null && rule.prefix_list_id == null
    ])
    error_message = "ECS/NLB/worker path must use SG references on TCP 5671 only."
  }
  assert {
    condition = (
      aws_vpc_security_group_ingress_rule.rabbitmq_endpoint.referenced_security_group_id == aws_security_group.client["automation"].id &&
      aws_vpc_security_group_egress_rule.automation_rabbitmq_endpoint.referenced_security_group_id == aws_security_group.rabbitmq_endpoint.id &&
      aws_vpc_security_group_egress_rule.rabbitmq_endpoint_workers.referenced_security_group_id == aws_security_group.client["platform"].id &&
      aws_vpc_security_group_ingress_rule.rabbitmq_endpoint_workers.referenced_security_group_id == aws_security_group.rabbitmq_endpoint.id
    )
    error_message = "Frontend and backend must match the explicit private NLB path."
  }
}

run "stage_broker_owner_identities" {
  command = plan
  variables {
    messaging = merge(var.messaging, { kafka_bootstrap_servers = [for i in range(3) : "kafka-${i}-0.kafka.uio-qa-messaging.svc.cluster.local:9093"] })
    broker_identities = { for name in ["kafka-0", "kafka-1", "kafka-2", "rabbitmq-0", "rabbitmq-1", "rabbitmq-2"] : name => {
      role_arn   = "arn:aws:iam::000000000000:role/qa-${name}"
      secret_arn = "arn:aws:secretsmanager:us-east-1:000000000000:secret:uio/qa/${name}-fixture"
    } }
  }
  assert {
    condition = length(aws_eks_pod_identity_association.broker) == 6 && alltrue([
      for name, member in aws_eks_pod_identity_association.broker : member.namespace == "uio-qa-messaging" && member.service_account == name
    ])
    error_message = "Associate six distinct preapproved broker owner roles without granting IAM policies."
  }
}

run "reject_partial_broker_owners" {
  command = plan
  variables {
    broker_identities = { kafka-0 = { role_arn = "arn:aws:iam::000000000000:role/qa-kafka-0", secret_arn = "arn:aws:secretsmanager:us-east-1:000000000000:secret:uio/qa/kafka-0-fixture" } }
  }
  expect_failures = [var.broker_identities]
}

run "reject_crossed_broker_owner_secret" {
  command = plan
  variables {
    messaging = merge(var.messaging, { kafka_bootstrap_servers = [for i in range(3) : "kafka-${i}-0.kafka.uio-qa-messaging.svc.cluster.local:9093"] })
    broker_identities = { for name in ["kafka-0", "kafka-1", "kafka-2", "rabbitmq-0", "rabbitmq-1", "rabbitmq-2"] : name => {
      role_arn   = "arn:aws:iam::000000000000:role/qa-${name}"
      secret_arn = "arn:aws:secretsmanager:us-east-1:000000000000:secret:uio/qa/studies-fixture"
    } }
  }
  expect_failures = [var.broker_identities]
}

run "reject_reused_application_broker_role" {
  command = plan
  variables {
    messaging = merge(var.messaging, { kafka_bootstrap_servers = [for i in range(3) : "kafka-${i}-0.kafka.uio-qa-messaging.svc.cluster.local:9093"] })
    broker_identities = { for name in ["kafka-0", "kafka-1", "kafka-2", "rabbitmq-0", "rabbitmq-1", "rabbitmq-2"] : name => {
      role_arn   = name == "kafka-0" ? var.platform.roles.studies : "arn:aws:iam::000000000000:role/qa-${name}"
      secret_arn = "arn:aws:secretsmanager:us-east-1:000000000000:secret:uio/qa/${name}-fixture"
    } }
  }
  expect_failures = [var.broker_identities]
}

override_data {
  target = data.aws_apigatewayv2_api.qa
  values = {
    protocol_type = "HTTP", disable_execute_api_endpoint = true
    tags          = { Project = "UIO-Market-Intelligence", Environment = "qa" }
  }
}

variables {
  messaging = {
    kafka_bootstrap_servers  = [for index in range(3) : "kafka-${index}.kafka.uio-qa-messaging.svc.cluster.local:9093"]
    rabbitmq_studies_host    = "rabbitmq.uio-qa-messaging.svc.cluster.local"
    rabbitmq_automation_host = "rabbitmq.qa.internal"
    rabbitmq_vhost           = "uio-qa"
  }
  platform = {
    roles = { for name in ["cni", "ebs", "load-balancer", "autoscaler", "accounts-access", "studies"] : name => "arn:aws:iam::000000000000:role/qa-${name}" }
    versions = {
      vpc-cni                = "v1.22.4-eksbuild.14"
      eks-pod-identity-agent = "v1.4.1-eksbuild.3"
      aws-ebs-csi-driver     = "v1.68.1-eksbuild.1"
      coredns                = "v1.13.2-eksbuild.75"
      kube-proxy             = "v1.35.3-eksbuild.69"
    }
  }
  application_secrets      = { for name in ["accounts-access", "studies"] : name => "arn:aws:secretsmanager:us-east-1:000000000000:secret:uio/qa/${name}-fixture" }
  expected_account_id      = "000000000000"
  owner                    = "fixture"
  environment              = "qa"
  network_cidr             = "10.42.0.0/16"
  eks_version              = "1.35"
  qa_api_id                = "synthetic"
  bastion_ami              = "ami-00000000000000000"
  origin_server_name       = "origin.example.invalid"
  listener_certificate_arn = "arn:aws:acm:us-east-1:000000000000:certificate/fixture"
  roles = {
    cluster         = "arn:aws:iam::000000000000:role/test-cluster"
    node            = "arn:aws:iam::000000000000:role/test-node"
    bastion_profile = "test-bastion"
  }
  app_digests = {
    accounts-access = "sha256:${sha256("accounts fixture")}"
    studies         = "sha256:${sha256("studies fixture")}"
  }
  recovery = { for name in ["accounts-access", "studies", "automation"] : name => {
    snapshot_arn = null, final_snapshot_name = "uio-qa-${name}-fixture"
  } }
  automation = {
    execution_role_arn = "arn:aws:iam::000000000000:role/test-execution"
    task_role_arn      = "arn:aws:iam::000000000000:role/test-task"
    images             = { for name in ["automation-adapter", "n8n"] : name => "sha256:${sha256(name)}" }
    secrets = { for name, keys in {
      n8n                = ["DB_POSTGRESDB_HOST", "DB_POSTGRESDB_DATABASE", "DB_POSTGRESDB_USER", "DB_POSTGRESDB_PASSWORD", "DB_POSTGRESDB_SSL_CA", "N8N_ENCRYPTION_KEY", "AUTOMATION_TOKEN", "UIO_N8N_RABBITMQ_CA", "UIO_N8N_RABBITMQ_CLIENT_CERT", "UIO_N8N_RABBITMQ_CLIENT_KEY", "UIO_N8N_RABBITMQ_KEY_PASSPHRASE"]
      automation-adapter = ["AUTOMATION_DB_URL", "AUTOMATION_TOKEN", "UIO_NOTIFICATION_CALLBACK_SECRET", "CALLBACK_URL"]
    } : name => { for key in keys : key => "arn:aws:secretsmanager:us-east-1:000000000000:secret:uio/qa/${key == "AUTOMATION_TOKEN" ? "automation-shared" : name}-fixture:${key}::00000000-0000-4000-8000-000000000001" } }
  }
}

run "isolated_capacity" {
  command = plan
  assert {
    condition = length(aws_eks_node_group.pool) == 9 && alltrue([
      for service in keys(var.app_digests) :
      sum([for g in aws_eks_node_group.pool : g.scaling_config[0].min_size if g.labels[module.placement.pool_key] == service]) == 2 &&
      sum([for g in aws_eks_node_group.pool : g.scaling_config[0].max_size if g.labels[module.placement.pool_key] == service]) == 3
    ])
    error_message = "Each service requires two dedicated baseline hosts and at most three."
  }
  assert {
    condition = alltrue([for name, pool in local.pools :
      pool.application ? alltrue([
        one(aws_eks_node_group.pool[name].taint).value == pool.service,
        one(aws_eks_node_group.pool[name].taint).key == module.placement.pool_key,
        one(aws_eks_node_group.pool[name].taint).effect == "NO_SCHEDULE",
        module.placement.deployments[pool.service].spec.template.spec.nodeSelector[module.placement.pool_key] == pool.service,
        one(module.placement.deployments[pool.service].spec.template.spec.tolerations).value == pool.service,
        module.placement.deployments[pool.service].spec.template.spec.affinity.podAntiAffinity.requiredDuringSchedulingIgnoredDuringExecution[0].topologyKey == "kubernetes.io/hostname",
        module.placement.deployments[pool.service].spec.template.spec.topologySpreadConstraints[0].whenUnsatisfiable == "DoNotSchedule",
        module.placement.support[pool.service].autoscaler.spec.minReplicas == 2,
        module.placement.support[pool.service].autoscaler.spec.maxReplicas == 3,
        endswith(one(module.placement.deployments[pool.service].spec.template.spec.containers).image, var.app_digests[pool.service])
      ]) : length(aws_eks_node_group.pool[name].taint) == 0
    ])
    error_message = "Pool taints, workload placement, disruption and scale boundaries must match."
  }
  assert {
    condition = aws_lb.internal.internal && !aws_instance.bastion.associate_public_ip_address && aws_ecs_service.automation.desired_count == 0 && alltrue([
      for db in aws_db_instance.owned : db.multi_az && db.storage_encrypted && !db.publicly_accessible && !db.skip_final_snapshot
    ])
    error_message = "Use private infrastructure, protected recovery and staged task activation."
  }
}
run "reject_wrong_environment" {
  command = plan
  variables { environment = "production" }
  expect_failures = [var.environment]
}

run "private_automation_amqps" {
  command = plan

  override_resource {
    target          = aws_security_group.client["automation"]
    override_during = plan
    values          = { id = "sg-00000000000000001" }
  }
  override_resource {
    target          = aws_security_group.client["platform"]
    override_during = plan
    values          = { id = "sg-00000000000000002" }
  }

  assert {
    condition = (
      aws_vpc_security_group_egress_rule.automation_amqps.security_group_id == aws_security_group.client["automation"].id &&
      aws_vpc_security_group_egress_rule.automation_amqps.referenced_security_group_id == aws_security_group.client["platform"].id &&
      aws_vpc_security_group_egress_rule.automation_amqps.ip_protocol == "tcp" &&
      aws_vpc_security_group_egress_rule.automation_amqps.from_port == 5671 &&
      aws_vpc_security_group_egress_rule.automation_amqps.to_port == 5671 &&
      aws_vpc_security_group_egress_rule.automation_amqps.cidr_ipv4 == null &&
      aws_vpc_security_group_egress_rule.automation_amqps.cidr_ipv6 == null &&
      aws_vpc_security_group_egress_rule.automation_amqps.prefix_list_id == null
    )
    error_message = "Automation AMQPS egress must allow exactly TCP 5671 to the platform broker security group."
  }
  assert {
    condition = (
      aws_vpc_security_group_ingress_rule.rabbitmq_automation.security_group_id == aws_security_group.client["platform"].id &&
      aws_vpc_security_group_ingress_rule.rabbitmq_automation.referenced_security_group_id == aws_security_group.client["automation"].id &&
      aws_vpc_security_group_ingress_rule.rabbitmq_automation.ip_protocol == "tcp" &&
      aws_vpc_security_group_ingress_rule.rabbitmq_automation.from_port == 5671 &&
      aws_vpc_security_group_ingress_rule.rabbitmq_automation.to_port == 5671 &&
      aws_vpc_security_group_ingress_rule.rabbitmq_automation.cidr_ipv4 == null &&
      aws_vpc_security_group_ingress_rule.rabbitmq_automation.cidr_ipv6 == null &&
      aws_vpc_security_group_ingress_rule.rabbitmq_automation.prefix_list_id == null
    )
    error_message = "Broker ingress must accept only TCP 5671 from the automation security group."
  }
  assert {
    condition = (
      aws_ecs_service.automation.network_configuration[0].security_groups == toset([aws_security_group.client["automation"].id]) &&
      !aws_ecs_service.automation.network_configuration[0].assign_public_ip
    )
    error_message = "Attach only the automation client group to private ECS tasks."
  }
  assert {
    condition     = contains(aws_launch_template.worker["platform"].vpc_security_group_ids, aws_security_group.client["platform"].id)
    error_message = "Platform broker workers must carry the AMQPS destination group."
  }
}
run "reject_duplicate_application_images" {
  command = plan
  variables {
    app_digests = { for service in ["accounts-access", "studies"] : service => "sha256:${sha256("same fixture")}" }
  }
  expect_failures = [var.app_digests]
}
run "broker_quorum_capacity" {
  command = plan
  assert {
    condition = length(output.broker_members) == 6 && alltrue([
      for member in values(output.broker_members) :
      member.nodeSelector[module.placement.pool_key] == "platform" && member.claim.spec.resources.requests.storage == "20Gi"
      ]) && output.broker_storage_class.reclaimPolicy == "Retain" && alltrue([
      for name, pool in local.pools : pool.minimum == 1 if !pool.application
    ])
    error_message = "Prepare independent zonal storage for broker members outside application capacity."
  }
}
run "reject_foreign_certificate" {
  command = plan
  variables { listener_certificate_arn = "arn:aws:acm:us-west-2:000000000000:certificate/fixture" }
  expect_failures = [var.listener_certificate_arn]
}
run "reject_foreign_snapshot" {
  command = plan
  variables {
    recovery = { for name in ["accounts-access", "studies", "automation"] : name => {
      snapshot_arn = "arn:aws:rds:us-east-1:000000000001:snapshot:uio-qa-${name}-other", final_snapshot_name = "uio-qa-${name}-fixture"
    } }
  }
  expect_failures = [var.recovery]
}
run "security_contract" {
  command = plan
  assert {
    condition = (
      jsondecode(aws_eks_addon.cni.configuration_values).enableNetworkPolicy == "true" &&
      jsondecode(aws_eks_addon.cni.configuration_values).env.NETWORK_POLICY_ENFORCING_MODE == "strict" &&
      one(aws_eks_addon.cni.pod_identity_association).role_arn == var.platform.roles["cni"] &&
      one(aws_eks_addon.runtime["aws-ebs-csi-driver"].pod_identity_association).role_arn == var.platform.roles["ebs"] &&
      length(aws_eks_pod_identity_association.workload) == 4
    )
    error_message = "Require enforcement and distinct identities for controllers and owners."
  }
  assert {
    condition = alltrue([for name, deploy in module.placement.deployments :
      deploy.spec.template.spec.volumes[0].csi.readOnly &&
      deploy.spec.template.spec.volumes[0].csi.volumeAttributes.secretProviderClass == name &&
      !deploy.spec.template.spec.automountServiceAccountToken &&
      local.secret_providers[name].spec.parameters.usePodIdentity == "true" &&
      local.secret_providers[name].spec.provider == "aws"
    ]) && local.namespace.metadata.labels["pod-security.kubernetes.io/enforce"] == "restricted"
    error_message = "Keep owner secrets in read-only CSI mounts under the matching service account."
  }
  assert {
    condition = (
      local.network_policies.deny.spec.policyTypes == ["Ingress", "Egress"] &&
      local.network_policies.studies.spec.ingress[0].from[0].podSelector.matchLabels.app == "accounts-access" &&
      local.network_policies.studies.spec.ingress[0].ports[0].port == 9091 &&
      local.network_policies.studies.spec.egress[3].ports[0].port == 5671 &&
      local.network_policies.studies.spec.egress[2].ports[0].port == 9093 &&
      alltrue([for peer in local.network_policies.accounts.spec.ingress[0].from :
        contains([for subnet in aws_subnet.ingress : subnet.cidr_block], peer.ipBlock.cidr) &&
        !contains([for subnet in aws_subnet.private : subnet.cidr_block], peer.ipBlock.cidr)
      ])
    )
    error_message = "Keep application ingress and messaging ports scoped to their private paths."
  }
}
run "reject_shared_workload_role" {
  command = plan
  variables {
    platform = {
      roles    = { for name in ["cni", "ebs", "load-balancer", "autoscaler", "accounts-access", "studies"] : name => "arn:aws:iam::000000000000:role/shared" }
      versions = var.platform.versions
    }
  }
  expect_failures = [var.platform]
}

run "secure_messaging_files_and_environment" {
  command = plan
  assert {
    condition = alltrue([for owner, provider in local.secret_providers :
      toset([for item in yamldecode(provider.spec.parameters.objects)[0].jmesPath : item.objectAlias]) == toset(concat(
      ["application.yaml", "tls.crt", "tls.key", "ca.crt", "rds-ca.crt"], owner == "studies" ? [for entry in values(local.messaging_files) : entry.encoded] : [])) &&
      alltrue([for item in yamldecode(provider.spec.parameters.objects)[0].jmesPath : item.filePermission == "0440"]) &&
      yamldecode(provider.spec.parameters.objects)[0].objectName == var.application_secrets[owner] &&
      !contains(keys(provider.spec), "secretObjects")
    ])
    error_message = "Only MS-02 may mount its encoded broker stores; no Kubernetes Secret synchronization is permitted."
  }
  assert {
    condition = (
      length(module.placement.deployments["accounts-access"].spec.template.spec.initContainers) == 0 &&
      length(module.placement.deployments["studies"].spec.template.spec.initContainers) == 1 &&
      one([for volume in module.placement.deployments["studies"].spec.template.spec.volumes : volume if volume.name == "messaging"]).emptyDir.medium == "Memory" &&
      one([for mount in one(module.placement.deployments["studies"].spec.template.spec.containers).volumeMounts : mount if mount.name == "messaging"]).readOnly &&
      module.placement.deployments["studies"].spec.template.spec.securityContext.fsGroup == 10001 &&
      one(module.placement.deployments["studies"].spec.template.spec.initContainers).image == one(module.placement.deployments["studies"].spec.template.spec.containers).image
    )
    error_message = "Decode only MS-02 stores under its non-root identity into a memory volume; mount the result read-only."
  }
  assert {
    condition = (alltrue([for key, value in local.studies_messaging_environment :
      one([for env in one(module.placement.deployments["studies"].spec.template.spec.containers).env : env.value if env.name == key]) == value
      ]) && local.studies_messaging_environment.MESSAGING_PROFILE == "mtls" &&
      local.studies_messaging_environment.KAFKA_REPLICATION_FACTOR == "3" && local.studies_messaging_environment.KAFKA_MIN_INSYNC_REPLICAS == "2" &&
    alltrue([for entry in values(local.messaging_files) : local.studies_messaging_environment[entry.property] == "/run/uio-messaging/${entry.file}"]))
    error_message = "The mounted store paths and exact MS-02 transport property names must match the secure client contract."
  }
  assert {
    condition = alltrue([for container in jsondecode(aws_ecs_task_definition.automation.container_definitions) :
      container.name != "n8n" ? !contains([for env in container.environment : env.name], "UIO_N8N_MESSAGING_PROFILE") : (
        container.entryPoint == ["tini", "--", "node", "/opt/uio/qa/messaging.cjs"] &&
        one([for env in container.environment : env.value if env.name == "UIO_N8N_MESSAGING_PROFILE"]) == "mtls-external" &&
        one([for env in container.environment : env.value if env.name == "UIO_N8N_RABBITMQ_PORT"]) == "5671"
    )]) && aws_ecs_service.automation.desired_count == 0
    error_message = "n8n alone must bootstrap its own verified AMQPS EXTERNAL credential; activation stays closed."
  }
}

run "reject_incorrect_broker_reference" {
  command = plan
  variables { messaging = merge(var.messaging, { rabbitmq_studies_host = "rabbitmq.public.example.com" }) }
  expect_failures = [var.messaging]
}
run "reject_duplicate_kafka_members" {
  command = plan
  variables { messaging = merge(var.messaging, { kafka_bootstrap_servers = [for index in range(3) : "kafka-0.kafka.uio-qa-messaging.svc.cluster.local:9093"] }) }
  expect_failures = [var.messaging]
}
run "reject_cross_owner_messaging_secret" {
  command = plan
  variables {
    automation = merge(var.automation, { secrets = merge(var.automation.secrets, {
      n8n = merge(var.automation.secrets.n8n, { UIO_N8N_RABBITMQ_CLIENT_KEY = var.application_secrets.studies })
    }) })
  }
  expect_failures = [var.automation]
}
run "reject_missing_n8n_identity" {
  command = plan
  variables {
    automation = merge(var.automation, { secrets = merge(var.automation.secrets, {
      n8n = { for key, arn in var.automation.secrets.n8n : key => arn if key != "UIO_N8N_RABBITMQ_CLIENT_KEY" }
    }) })
  }
  expect_failures = [aws_ecs_task_definition.automation]
}
run "reject_shared_application_bundle" {
  command = plan
  variables { application_secrets = { accounts-access = var.application_secrets["accounts-access"], studies = var.application_secrets["accounts-access"] } }
  expect_failures = [var.application_secrets]
}

run "reject_incorrect_json_field_reference" {
  command = plan
  variables {
    automation = merge(var.automation, { secrets = merge(var.automation.secrets, {
      n8n = merge(var.automation.secrets.n8n, { UIO_N8N_RABBITMQ_CLIENT_KEY = var.automation.secrets.n8n.UIO_N8N_RABBITMQ_CA })
    }) })
  }
  expect_failures = [var.automation]
}
run "reject_unpinned_shared_token" {
  command = plan
  variables {
    automation = merge(var.automation, { secrets = { for owner, entries in var.automation.secrets : owner => merge(entries, {
      AUTOMATION_TOKEN = "arn:aws:secretsmanager:us-east-1:000000000000:secret:uio/qa/automation-shared-fixture:AUTOMATION_TOKEN::"
    }) } })
  }
  expect_failures = [var.automation]
}
