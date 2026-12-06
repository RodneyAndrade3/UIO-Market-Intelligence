mock_provider "aws" {
  override_during = plan
}

override_data {
  target = data.aws_vpc.qa
  values = { id = "vpc-00000000000000001", tags = { Project = "UIO-Market-Intelligence", Environment = "qa" } }
}

override_data {
  target = data.aws_route_table.qa
  values = { vpc_id = "vpc-00000000000000001" }
}

override_data {
  target = data.aws_security_group.studies
  values = { vpc_id = "vpc-00000000000000001", tags = { Service = "studies" } }
}

override_data {
  target = data.aws_subnet.application["us-east-1a"]
  values = { vpc_id = "vpc-00000000000000001", availability_zone = "us-east-1a", map_public_ip_on_launch = false }
}

override_data {
  target = data.aws_subnet.application["us-east-1b"]
  values = { vpc_id = "vpc-00000000000000001", availability_zone = "us-east-1b", map_public_ip_on_launch = false }
}

override_data {
  target = data.aws_ami.broker
  values = { id = "ami-00000000000000001", architecture = "x86_64", root_device_type = "ebs", virtualization_type = "hvm" }
}

override_data {
  target = data.aws_iam_instance_profile.academy
  values = {
    name     = "LabInstanceProfile"
    arn      = "arn:aws:iam::000000000000:instance-profile/LabInstanceProfile"
    role_arn = "arn:aws:iam::000000000000:role/LabRole"
  }
}

variables {
  owner               = "fixture"
  expected_account_id = "000000000000"
  broker_ami          = { id = "ami-00000000000000001", owner_id = "000000000000" }
  data_key_arn        = "arn:aws:kms:us-east-1:000000000000:key/00000000-0000-4000-8000-000000000000"
  attachment = {
    vpc_id                 = "vpc-00000000000000001"
    private_route_table_id = "rtb-00000000000000001"
    private_subnet_ids = {
      us-east-1a = "subnet-00000000000000001"
      us-east-1b = "subnet-00000000000000002"
    }
    studies_security_group = "sg-00000000000000001"
  }
  third_subnet = { availability_zone = "us-east-1c", cidr = "10.42.5.0/24" }
}

run "private_infrastructure_without_activation" {
  command = plan

  assert {
    condition = (
      length(aws_instance.broker) == 3 &&
      toset([for disk in aws_ebs_volume.broker : disk.availability_zone]) == toset(["us-east-1a", "us-east-1b", "us-east-1c"]) &&
      length(aws_route53_record.broker) == 6 &&
      length(aws_route53_zone.brokers.vpc) == 1 &&
      aws_route53_zone.brokers.name == "messaging.qa.internal" &&
      alltrue([for host in aws_instance.broker : !host.associate_public_ip_address && host.metadata_options[0].http_tokens == "required" && host.root_block_device[0].encrypted]) &&
      length(aws_ebs_volume.broker) == 6 &&
      alltrue([for volume in aws_ebs_volume.broker : volume.encrypted && volume.kms_key_id == var.data_key_arn]) &&
      length(aws_volume_attachment.broker) == 6
    )
    error_message = "The plan must provision three private hosts in distinct AZs and six encrypted data disks with private DNS."
  }

  assert {
    condition = (
      aws_db_instance.automation.storage_encrypted &&
      aws_db_instance.automation.manage_master_user_password &&
      aws_db_instance.automation.deletion_protection &&
      !aws_db_instance.automation.publicly_accessible &&
      length(aws_ecs_service.automation) == 0 &&
      length(aws_ecs_task_definition.automation) == 0 &&
      toset([for rule in aws_vpc_security_group_ingress_rule.broker_client : rule.from_port]) == toset([5671, 9093])
    )
    error_message = "Provision a separate private database, only the private broker client ports and zero automation tasks."
  }
}

run "reject_third_node_in_existing_az" {
  command = plan
  variables {
    third_subnet = { availability_zone = "us-east-1a", cidr = "10.42.5.0/24" }
  }
  expect_failures = [var.third_subnet]
}

run "reject_unrelated_vpc" {
  command = plan
  override_data {
    target = data.aws_route_table.qa
    values = { vpc_id = "vpc-00000000000000002" }
  }
  expect_failures = [terraform_data.attachment]
}

run "pin_proposed_automation_but_leave_it_stopped" {
  command = plan
  override_resource {
    target          = aws_db_instance.automation
    values          = { address = "automation.qa.example.invalid" }
    override_during = plan
  }
  override_resource {
    target          = aws_route53_record.broker["rabbitmq-0"]
    values          = { fqdn = "rabbitmq-0.messaging.qa.internal" }
    override_during = plan
  }
  variables {
    automation = {
      execution_role_arn = "arn:aws:iam::000000000000:role/LabRole"
      images             = { for name in ["n8n", "automation-adapter"] : name => "sha256:${sha256(name)}" }
      secrets = {
        for name, keys in {
          n8n                = ["DB_POSTGRESDB_DATABASE", "DB_POSTGRESDB_USER", "DB_POSTGRESDB_PASSWORD", "DB_POSTGRESDB_SSL_CA", "N8N_ENCRYPTION_KEY", "AUTOMATION_TOKEN", "UIO_N8N_RABBITMQ_CA", "UIO_N8N_RABBITMQ_CLIENT_CERT", "UIO_N8N_RABBITMQ_CLIENT_KEY", "UIO_N8N_RABBITMQ_KEY_PASSPHRASE"]
          automation-adapter = ["AUTOMATION_DB_URL", "AUTOMATION_TOKEN", "UIO_NOTIFICATION_CALLBACK_SECRET", "AUTOMATION_DB_TLS_CA", "UIO_CALLBACK_TLS_CA"]
        } : name => { for key in keys : key => "arn:aws:secretsmanager:us-east-1:000000000000:secret:uio/qa/${key == "AUTOMATION_TOKEN" ? "automation-shared" : name}-fixture:${key}::00000000-0000-4000-8000-000000000001" }
      }
    }
  }
  assert {
    condition = (
      aws_ecs_service.automation[0].desired_count == 0 && aws_ecs_task_definition.automation[0].task_role_arn == null &&
      !aws_ecs_service.automation[0].network_configuration[0].assign_public_ip &&
      alltrue([for container in jsondecode(aws_ecs_task_definition.automation[0].container_definitions) :
        can(regex("@sha256:[a-f0-9]{64}$", container.image)) && try(length(container.portMappings), 0) == 0
      ])
    )
    error_message = "The Fargate task must use pinned images, have no public entry and remain stopped."
  }
}

run "keep_consumer_off_without_the_private_callback_route" {
  command = plan
  variables { automation_desired_count = 1 }
  expect_failures = [var.automation_desired_count]
}

run "prepare_private_assets_without_a_task_or_secret_values" {
  command = plan
  variables { automation_accounts_security_group_id = "sg-00000000000000002" }
  override_data {
    target = data.aws_security_group.automation_accounts[0]
    values = {
      id     = "sg-00000000000000002"
      vpc_id = "vpc-00000000000000001"
      tags   = { Project = "UIO-Market-Intelligence", Environment = "qa", Service = "accounts-access" }
    }
  }
  assert {
    condition = (
      length(aws_ecs_service.automation) == 0 &&
      length(aws_ecr_repository.automation_image) == 2 &&
      alltrue([for repository in aws_ecr_repository.automation_image : repository.image_tag_mutability == "IMMUTABLE"]) &&
      length(aws_secretsmanager_secret.automation_bundle) == 3 &&
      aws_vpc_security_group_ingress_rule.automation_callback[0].security_group_id == "sg-00000000000000002" &&
      aws_vpc_security_group_ingress_rule.automation_callback[0].from_port == 8080 &&
      aws_vpc_security_group_ingress_rule.automation_callback[0].cidr_ipv4 == null
    )
    error_message = "Prepare only private dependencies and keep the automation consumer absent."
  }
}
