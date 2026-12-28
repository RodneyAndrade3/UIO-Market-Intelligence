locals {
  # Keep the original launcher bytes when disabled. In main a user_data
  # change replaces a host. In QA the entire launcher is pinned by SSM hash.
  launcher = { for owner in keys(local.services) : owner => templatefile("${path.module}/launcher.py.tftpl", {
    runtime    = join("", [file("${path.module}/owner_runtime.py"), contains(keys(local.ten_services), owner) ? file("${path.module}/ten_runtime.py") : ""])
    survey     = owner == "surveys"
    commercial = var.enable_commercial_services && owner != "geography-competition" && !contains(keys(local.ten_services), owner)
    extension  = file("${path.module}/commercial_runtime.py")
  }) }
}

locals {
  owner_config = { for owner, service in local.services : owner => merge({
    owner     = owner
    account   = var.expected_account_id
    region    = "us-east-1"
    instance  = aws_instance.application[owner].id
    hostname  = aws_route53_record.application[owner].fqdn
    studies   = "studies.${var.attachment.private_domain}"
    geography = "geography-competition.${var.attachment.private_domain}"
    identity  = service.identity
    db_host   = aws_db_instance.owned[owner].address
    db_name   = service.db_name
    db_user   = service.db_user

    repository = aws_ecr_repository.image[owner].repository_url
    secret_arn = aws_secretsmanager_secret.application[owner].arn
    log_group  = aws_cloudwatch_log_group.application[owner].name
    }, owner == "audit-retention" ? {
    journal_host = aws_db_instance.owned["suppression"].address
  } : {}, owner == "reports" ? { archive_volume = aws_ebs_volume.reports[0].id } : {}) }
  operations = merge(
    { for owner in keys(local.services) : "${owner}/release" => { owner = owner, action = "release" } },
    { for owner in keys(local.services) : "${owner}/first-seed" => { owner = owner, action = "first-seed" } },
    var.enable_ten_services ? { "audit-retention/provision" = { owner = "audit-retention", action = "provision" } } : {},
  )
}

# Commands require a reviewed caller, exact target instance, parameter and
# document version. An association would implicitly activate the release on apply.
resource "aws_ssm_document" "operation" {
  for_each        = local.operations
  name            = "uio-qa-${each.value.owner}-${each.value.action}"
  document_type   = "Command"
  document_format = "JSON"

  content = jsonencode({
    schemaVersion = "2.2"
    description   = "Manually run the reviewed QA expansion ${each.value.action} on the bound private owner host."
    parameters = merge({
      BundleVersion = {
        type              = "String"
        interpolationType = "ENV_VAR"
        allowedPattern    = "^[A-Za-z0-9-]{32,64}$"
      }
      }, each.value.action != "first-seed" ? {
      ImageDigest = {
        type              = "String"
        interpolationType = "ENV_VAR"
        allowedPattern    = "^sha256:[a-f0-9]{64}$"
      }
    } : {})
    mainSteps = [{
      action = "aws:runShellScript"
      name   = "ownerOperation"
      inputs = {
        timeoutSeconds = "720"
        runCommand = [templatefile("${path.module}/owner-operation.sh.tftpl", {
          action = each.value.action
          config = base64encode(jsonencode(merge(local.owner_config[each.value.owner], each.value.action == "first-seed" ? {
            admin_secret_arn = aws_db_instance.owned[each.value.owner].master_user_secret[0].secret_arn
            } : {}, each.key == "audit-retention/first-seed" ? {
            journal_admin_secret_arn = aws_db_instance.owned["suppression"].master_user_secret[0].secret_arn
          } : {})))
          runner       = filebase64("${path.module}/owner_operation.py")
          runtime      = contains(keys(local.ten_services), each.value.owner) ? base64gzip(local.launcher[each.value.owner]) : base64encode(local.launcher[each.value.owner])
          compression  = contains(keys(local.ten_services), each.value.owner) ? " | gzip -d" : ""
          audit_runner = each.value.owner == "audit-retention" && each.value.action != "release" ? filebase64("${path.module}/audit_operation.py") : ""
          support      = filebase64("${path.module}/../runtime-ec2/host_service.py")
          systemd      = filebase64("${path.module}/uio-qa.service")
          database     = each.value.action == "first-seed" ? filebase64("${path.module}/first_seed.py") : ""
          seed_guard   = each.value.action == "first-seed" ? filebase64("${path.module}/../runtime-ec2/bootstrap_database.py") : ""
        })]
      }
    }]
  })
  tags = { Service = each.value.owner }
}
