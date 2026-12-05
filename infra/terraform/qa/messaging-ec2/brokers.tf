locals {
  # Keep member labels stable when planning subsequent releases.
  member_zones = concat(sort(keys(var.attachment.private_subnet_ids)), [var.third_subnet.availability_zone])
  member_subnets = {
    for index, az in local.member_zones : tostring(index) => {
      zone   = az
      subnet = index == 2 ? aws_subnet.platform.id : var.attachment.private_subnet_ids[az]
    }
  }
  data_disks = {
    for entry in setproduct(keys(local.member_subnets), ["kafka", "rabbitmq"]) :
    "${entry[1]}-${entry[0]}" => { member = entry[0], broker = entry[1] }
  }
}

data "aws_ami" "broker" {
  owners = [var.broker_ami.owner_id]
  filter {
    name   = "image-id"
    values = [var.broker_ami.id]
  }
}

data "aws_iam_instance_profile" "academy" {
  name = "LabInstanceProfile"
}

resource "aws_instance" "broker" {
  for_each                    = local.member_subnets
  ami                         = data.aws_ami.broker.id
  instance_type               = "t3.medium"
  subnet_id                   = each.value.subnet
  associate_public_ip_address = false
  iam_instance_profile        = data.aws_iam_instance_profile.academy.name
  vpc_security_group_ids      = [aws_security_group.messaging["brokers"].id]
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
    volume_size = 30
    volume_type = "gp3"
  }
  lifecycle {
    precondition {
      condition = (
        data.aws_ami.broker.architecture == "x86_64" &&
        data.aws_ami.broker.root_device_type == "ebs" &&
        data.aws_ami.broker.virtualization_type == "hvm" &&
        data.aws_iam_instance_profile.academy.arn == "arn:aws:iam::${var.expected_account_id}:instance-profile/LabInstanceProfile" &&
        data.aws_iam_instance_profile.academy.role_arn == "arn:aws:iam::${var.expected_account_id}:role/LabRole"
      )
      error_message = "Use the approved x86_64 EBS AMI and the exact Academy profile in the QA account."
    }
  }
  tags       = { Name = "uio-qa-brokers-${each.key}", Service = "brokers" }
  depends_on = [aws_route_table_association.platform]
}

resource "aws_ebs_volume" "broker" {
  for_each          = local.data_disks
  availability_zone = local.member_subnets[each.value.member].zone
  type              = "gp3"
  size              = 20
  encrypted         = true
  kms_key_id        = var.data_key_arn
  tags              = { Name = "uio-qa-${each.key}-data", Service = each.value.broker }
  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_volume_attachment" "broker" {
  for_each    = local.data_disks
  device_name = each.value.broker == "kafka" ? "/dev/sdf" : "/dev/sdg"
  volume_id   = aws_ebs_volume.broker[each.key].id
  instance_id = aws_instance.broker[each.value.member].id
}

# The approved n8n image accepts broker hostnames ending in .qa.internal.
# Keep this namespace separate from the existing uio-qa.internal service zone.
resource "aws_route53_zone" "brokers" {
  name = "messaging.qa.internal"
  vpc {
    vpc_id = data.aws_vpc.qa.id
  }
  tags       = { Service = "messaging" }
  depends_on = [terraform_data.attachment]
}

resource "aws_route53_record" "broker" {
  for_each = local.data_disks
  zone_id  = aws_route53_zone.brokers.zone_id
  name     = "${each.key}.${aws_route53_zone.brokers.name}"
  type     = "A"
  ttl      = 60
  records  = [aws_instance.broker[each.value.member].private_ip]
}
