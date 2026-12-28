data "aws_ami" "host" {
  owners = ["amazon"]
  filter {
    name   = "image-id"
    values = [var.host_ami]
  }
  filter {
    name   = "state"
    values = ["available"]
  }
}

data "aws_ssm_parameter" "reviewed_ami" {
  # The public parameter is read by name. The instance precondition pins its returned version and image.
  name            = "/aws/service/ecs/optimized-ami/amazon-linux-2023/recommended"
  with_decryption = false
}

data "aws_iam_instance_profile" "application" {
  for_each = var.instance_profiles
  name     = each.value
}

resource "aws_instance" "application" {
  for_each                    = local.services
  ami                         = data.aws_ami.host.id
  instance_type               = "t3.medium"
  subnet_id                   = var.attachment.application_subnet_ids[each.value.az]
  associate_public_ip_address = false
  iam_instance_profile        = data.aws_iam_instance_profile.application[each.key].name
  vpc_security_group_ids      = [aws_security_group.application[each.key].id]
  user_data_replace_on_change = true
  user_data                   = file("${path.module}/host-bootstrap.sh")
  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
    http_protocol_ipv6          = "disabled"
    instance_metadata_tags      = "disabled"
  }
  root_block_device {
    encrypted   = true
    kms_key_id  = var.data_key_arn
    volume_type = "gp3"
    volume_size = 30
  }
  tags        = { Name = "uio-qa-${each.key}", Service = each.key }
  volume_tags = { Service = each.key }

  lifecycle {
    precondition {
      condition = (
        data.aws_ami.host.id == try(jsondecode(nonsensitive(data.aws_ssm_parameter.reviewed_ami.value)).image_id, null) &&
        data.aws_ssm_parameter.reviewed_ami.version == var.host_ami_parameter_version &&
        data.aws_ami.host.architecture == "x86_64" && data.aws_ami.host.root_device_type == "ebs" &&
        data.aws_ami.host.virtualization_type == "hvm"
      )
      error_message = "The AMI must match the pinned Amazon recommendation version and support encrypted x86_64 EC2."
    }
    precondition {
      condition = alltrue([
        for profile in values(data.aws_iam_instance_profile.application) :
        startswith(profile.arn, "arn:aws:iam::${var.expected_account_id}:instance-profile/") &&
        startswith(profile.role_arn, "arn:aws:iam::${var.expected_account_id}:role/") &&
        (var.iam_mode == "academy" || !endswith(profile.role_arn, "/LabRole"))
        ]) && (var.iam_mode == "academy" ? alltrue([
          for profile in values(data.aws_iam_instance_profile.application) :
          profile.arn == "arn:aws:iam::${var.expected_account_id}:instance-profile/LabInstanceProfile" &&
          profile.role_arn == "arn:aws:iam::${var.expected_account_id}:role/LabRole"
      ]) : length(distinct([for profile in values(data.aws_iam_instance_profile.application) : profile.role_arn])) == length(local.services))
      error_message = "Use separate QA owner roles or the exact unmodified Academy LabRole."
    }
  }
}
