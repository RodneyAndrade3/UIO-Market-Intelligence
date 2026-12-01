# Only nonsecret release references/code enter the SSM document or Terraform state.
# Updating the image/bundle document updates the service in place, not the EC2 host.
resource "aws_ssm_document" "application" {
  for_each        = local.boot_config
  name            = "uio-qa-${each.key}"
  document_type   = "Command"
  document_format = "JSON"
  content = jsonencode({
    schemaVersion = "2.2"
    description   = "Install the reviewed partial QA owner release without changing its host."
    mainSteps = [{
      action = "aws:runShellScript", name = "ownerRelease"
      inputs = {
        timeoutSeconds = "180"
        runCommand = [templatefile("${path.module}/bootstrap.sh.tftpl", {
          config = base64encode(jsonencode(local.boot_config[each.key]))
          runner = filebase64("${path.module}/host_service.py")
        })]
      }
    }]
  })
  tags = { Service = each.key }
}
resource "aws_ssm_association" "application" {
  for_each         = local.boot_config
  association_name = "uio-qa-${each.key}"
  name             = aws_ssm_document.application[each.key].name
  document_version = aws_ssm_document.application[each.key].latest_version
  targets {
    key    = "InstanceIds"
    values = [aws_instance.application[each.key].id]
  }
  depends_on = [aws_route53_record.application]
}
