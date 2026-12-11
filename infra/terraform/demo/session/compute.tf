data "aws_ami" "host" {
  for_each = local.session
  owners   = ["amazon"]
  filter {
    name   = "image-id"
    values = [coalesce(var.host_ami, "ami-00000000000000000")]
  }
  filter {
    name   = "architecture"
    values = ["x86_64"]
  }
  filter {
    name   = "name"
    values = ["al2023-ami-ecs-hvm-*-x86_64"]
  }
  filter {
    name   = "state"
    values = ["available"]
  }
}

data "aws_iam_instance_profile" "owner" {
  for_each = var.session_open ? var.instance_profiles : {}
  name     = each.value
}

resource "terraform_data" "contract" {
  lifecycle {
    precondition {
      condition = !var.session_open || (
        var.host_ami != null && toset(keys(var.instance_profiles)) == toset(keys(local.owners))
      )
      error_message = "An open session needs the reviewed AMI and all four explicit instance profiles."
    }
    precondition {
      condition     = length(var.release) == 0 || toset(keys(var.release)) == toset(keys(local.owners))
      error_message = "Release all four owners from one approved artifact set, or omit all releases."
    }
    precondition {
      condition     = !var.allow_shared_academy_profile || endswith(var.expected_account_id, "4309")
      error_message = "The shared Academy profile is approved only for synthetic data in the account ending in 4309."
    }
    precondition {
      condition = !var.session_open || (
        var.allow_shared_academy_profile ? alltrue([
          for profile in data.aws_iam_instance_profile.owner :
          profile.arn == "arn:aws:iam::${var.expected_account_id}:instance-profile/LabInstanceProfile" &&
          profile.role_arn == "arn:aws:iam::${var.expected_account_id}:role/LabRole"
          ]) : (
          alltrue([
            for profile in data.aws_iam_instance_profile.owner :
            startswith(profile.arn, "arn:aws:iam::${var.expected_account_id}:instance-profile/") &&
            startswith(profile.role_arn, "arn:aws:iam::${var.expected_account_id}:role/") &&
            !endswith(profile.role_arn, "/LabRole")
          ]) && length(distinct([for profile in data.aws_iam_instance_profile.owner : profile.role_arn])) == 4
        )
      )
      error_message = "Use four distinct roles in the main account or explicitly opt in to the unmodified Academy profile."
    }
  }
}

resource "aws_instance" "owner" {
  for_each                    = local.active_owners
  ami                         = data.aws_ami.host["active"].id
  instance_type               = "t3.medium"
  subnet_id                   = aws_subnet.app.id
  associate_public_ip_address = false
  vpc_security_group_ids      = [aws_security_group.owner[each.key].id]
  iam_instance_profile        = lookup(var.instance_profiles, each.key, null)
  user_data_replace_on_change = true
  user_data_base64 = base64gzip(templatefile("${path.module}/host.sh.tftpl", {
    support = filebase64("${path.module}/../../qa/runtime-ec2/host_service.py")
    runner  = filebase64("${path.module}/run_owner.py")
    config = base64encode(jsonencode({
      owner      = each.key
      identity   = "spiffe://uio/${each.value.id}"
      hostname   = "${each.key}.${local.domain}"
      region     = "us-east-1"
      domain     = local.domain
      db_host    = aws_db_instance.owner[each.key].address
      db_name    = each.value.db
      db_user    = each.value.user
      secret_arn = aws_secretsmanager_secret.owner[each.key].arn
      repository = aws_ecr_repository.owner[each.key].repository_url
      release    = lookup(var.release, each.key, null)
    }))
    activate = contains(keys(var.release), each.key)
  }))

  credit_specification { cpu_credits = "standard" }

  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
    http_protocol_ipv6          = "disabled"
    instance_metadata_tags      = "disabled"
  }

  root_block_device {
    volume_type           = "gp3"
    volume_size           = 30
    encrypted             = true
    kms_key_id            = aws_kms_key.data.arn
    delete_on_termination = true
  }

  tags = { Name = "uio-main-${each.key}", Service = each.key }
  depends_on = [
    terraform_data.contract, aws_route.app_egress, aws_route_table_association.app,
    aws_vpc_security_group_egress_rule.https, aws_vpc_security_group_egress_rule.db,
    aws_vpc_security_group_egress_rule.rpc,
  ]
}
