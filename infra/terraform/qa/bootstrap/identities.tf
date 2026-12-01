locals { identity_owners = var.iam_mode == "owned" ? local.owners : toset([]) }
data "aws_iam_instance_profile" "academy" {
  count = var.iam_mode == "academy" ? 1 : 0
  name  = "LabInstanceProfile"
  lifecycle {
    postcondition {
      condition     = self.arn == "arn:aws:iam::${var.expected_account_id}:instance-profile/LabInstanceProfile" && self.role_arn == "arn:aws:iam::${var.expected_account_id}:role/LabRole"
      error_message = "Academy mode may only reuse the target account's unmodified LabInstanceProfile/LabRole."
    }
  }
}
resource "aws_iam_role" "owner" {
  for_each = local.identity_owners
  name     = "uio-qa-${each.key}"
  assume_role_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Action = "sts:AssumeRole", Principal = { Service = "ec2.amazonaws.com" } }]
  })
  tags = { Service = each.key }
  lifecycle { prevent_destroy = true }
}
resource "aws_iam_instance_profile" "owner" {
  for_each = local.identity_owners
  name     = "uio-qa-${each.key}"
  role     = aws_iam_role.owner[each.key].name
  tags     = { Service = each.key }
  lifecycle { prevent_destroy = true }
}
resource "aws_iam_role_policy_attachment" "ssm" {
  for_each   = local.identity_owners
  role       = aws_iam_role.owner[each.key].name
  policy_arn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
}
resource "aws_iam_role_policy" "application" {
  for_each = local.identity_owners
  name     = "uio-qa-owned-runtime"
  role     = aws_iam_role.owner[each.key].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      { Sid = "RegistryLogin", Effect = "Allow", Action = "ecr:GetAuthorizationToken", Resource = "*" },
      { Sid = "OwnedImage", Effect = "Allow", Action = ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"], Resource = "arn:aws:ecr:us-east-1:${var.expected_account_id}:repository/uio/qa/${each.key}" },
      { Sid = "OwnedBundle", Effect = "Allow", Action = "secretsmanager:GetSecretValue", Resource = aws_secretsmanager_secret.owner[each.key].arn },
      {
        Sid = "OwnedSecretDecrypt", Effect = "Allow", Action = "kms:Decrypt", Resource = aws_kms_key.data.arn
        Condition = { StringEquals = {
          "kms:ViaService"                  = "secretsmanager.us-east-1.amazonaws.com"
          "kms:EncryptionContext:SecretARN" = aws_secretsmanager_secret.owner[each.key].arn
        } }
      },
      { Sid = "OwnedLogs", Effect = "Allow", Action = ["logs:CreateLogStream", "logs:DescribeLogStreams", "logs:PutLogEvents"], Resource = "arn:aws:logs:us-east-1:${var.expected_account_id}:log-group:/uio/qa/${each.key}:*" }
    ]
  })
}
