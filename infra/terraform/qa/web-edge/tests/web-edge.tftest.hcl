mock_provider "aws" {
  override_during = plan

  mock_data "aws_caller_identity" {
    defaults = { account_id = "000000003748" }
  }
  mock_resource "aws_s3_bucket" {
    defaults = {
      arn                         = "arn:aws:s3:::uio-qa-000000003748-web"
      bucket_regional_domain_name = "uio-qa-000000003748-web.s3.us-east-1.amazonaws.com"
    }
  }
  mock_resource "aws_cloudfront_origin_access_control" {
    defaults = { id = "EQAORIGIN" }
  }
  mock_resource "aws_cloudfront_function" {
    defaults = { arn = "arn:aws:cloudfront::000000003748:function/uio-qa-web-spa" }
  }
  mock_resource "aws_cloudfront_distribution" {
    defaults = {
      arn         = "arn:aws:cloudfront::000000003748:distribution/EQAWEB"
      domain_name = "dqaweb.cloudfront.net"
      id          = "EQAWEB"
    }
  }
}

variables {
  owner               = "qa-test"
  expected_account_id = "000000003748"
  qa_public_hostname  = "ms01.qa.synthetic-site.org"
}

run "private_web_and_authenticated_api" {
  command = plan

  assert {
    condition = (
      output.web_bucket == "uio-qa-000000003748-web" &&
      output.distribution_id == "EQAWEB" && output.web_domain == "dqaweb.cloudfront.net" &&
      aws_cloudfront_distribution.web.enabled &&
      aws_cloudfront_distribution.web.default_root_object == "index.html" &&
      aws_cloudfront_distribution.web.viewer_certificate[0].cloudfront_default_certificate &&
      length(aws_cloudfront_distribution.web.custom_error_response) == 0
    )
    error_message = "Expose the QA default domain and bucket without any distribution-wide error fallback."
  }

  assert {
    condition = (
      length(aws_cloudfront_distribution.web.origin) == 2 &&
      aws_cloudfront_origin_access_control.web.origin_access_control_origin_type == "s3" &&
      aws_cloudfront_origin_access_control.web.signing_protocol == "sigv4" &&
      aws_cloudfront_origin_access_control.web.signing_behavior == "always" &&
      length([for o in aws_cloudfront_distribution.web.origin : o if(
        o.origin_id == "uio-qa-web" &&
        o.domain_name == "uio-qa-000000003748-web.s3.us-east-1.amazonaws.com" &&
        o.origin_access_control_id == "EQAORIGIN" &&
        !try(length(o.origin_path) > 0, false) && length(o.custom_origin_config) == 0
      )]) == 1
    )
    error_message = "Use the private regional S3 REST origin with mandatory OAC signing."
  }

  assert {
    condition = (
      length(jsondecode(aws_s3_bucket_policy.web.policy).Statement) == 2 &&
      jsondecode(aws_s3_bucket_policy.web.policy).Statement[0] == {
        Sid       = "DenyInsecureTransport"
        Effect    = "Deny"
        Principal = "*"
        Action    = "s3:*"
        Resource  = ["arn:aws:s3:::uio-qa-000000003748-web", "arn:aws:s3:::uio-qa-000000003748-web/*"]
        Condition = { Bool = { "aws:SecureTransport" = "false" } }
      } &&
      jsondecode(aws_s3_bucket_policy.web.policy).Statement[1] == {
        Sid       = "AllowDistributionRead"
        Effect    = "Allow"
        Principal = { Service = "cloudfront.amazonaws.com" }
        Action    = "s3:GetObject"
        Resource  = "arn:aws:s3:::uio-qa-000000003748-web/*"
        Condition = { StringEquals = { "AWS:SourceArn" = "arn:aws:cloudfront::000000003748:distribution/EQAWEB" } }
      }
    )
    error_message = "Deny plaintext access and grant only this distribution read access to web objects."
  }

  assert {
    condition = (
      aws_cloudfront_function.spa.publish &&
      aws_cloudfront_function.spa.runtime == "cloudfront-js-2.0" &&
      aws_cloudfront_function.spa.code == file("${path.module}/spa.js") &&
      alltrue([for b in aws_cloudfront_distribution.web.default_cache_behavior : (
        b.target_origin_id == "uio-qa-web" && b.viewer_protocol_policy == "redirect-to-https" &&
        toset(b.allowed_methods) == toset(["GET", "HEAD"]) &&
        b.cache_policy_id == "658327ea-f89d-4fab-a63d-7e88639e58f6" &&
        one(b.function_association).event_type == "viewer-request" &&
        one(b.function_association).function_arn == "arn:aws:cloudfront::000000003748:function/uio-qa-web-spa"
      )])
    )
    error_message = "The tested viewer-request function belongs only on read-only web traffic."
  }

  assert {
    condition = length([for o in aws_cloudfront_distribution.web.origin : o if(
      o.origin_id == "uio-qa-ms01" && o.domain_name == var.qa_public_hostname &&
      !try(length(o.origin_path) > 0, false) &&
      try(o.custom_origin_config[0].origin_protocol_policy == "https-only" &&
        o.custom_origin_config[0].https_port == 443 &&
      toset(o.custom_origin_config[0].origin_ssl_protocols) == toset(["TLSv1.2"]), false)
    )]) == 1
    error_message = "Pass the complete original API path to the approved TLS origin."
  }

  assert {
    condition = (
      [for b in aws_cloudfront_distribution.web.ordered_cache_behavior : b.path_pattern] == ["/api", "/api/*"] &&
      alltrue([for b in aws_cloudfront_distribution.web.ordered_cache_behavior : (
        b.target_origin_id == "uio-qa-ms01" && b.viewer_protocol_policy == "https-only" &&
        toset(b.allowed_methods) == toset(["GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE"]) &&
        b.cache_policy_id == "4135ea2d-6df8-44a3-9df3-4b5a84be39ad" &&
        b.origin_request_policy_id == "b689b0a8-53d0-40ab-baf2-68738e2966ac" &&
        length(b.function_association) == 0 && length(b.lambda_function_association) == 0
    )]))
    error_message = "Both API routes must bypass caching and rewrites, retaining viewer credentials and replacing Host."
  }
}

run "same_suffix_wrong_account" {
  command = plan
  variables { expected_account_id = "111111113748" }
  expect_failures = [data.aws_caller_identity.current]
}

run "wrong_lab" {
  command = plan
  variables { expected_account_id = "000000004309" }
  expect_failures = [var.expected_account_id]
}

run "suffix_only" {
  command = plan
  variables { expected_account_id = "3748" }
  expect_failures = [var.expected_account_id]
}

run "private_origin" {
  command = plan
  variables { qa_public_hostname = "accounts.uio-qa.internal" }
  expect_failures = [var.qa_public_hostname]
}

run "origin_with_scheme_and_path" {
  command = plan
  variables { qa_public_hostname = "https://ms01.qa.synthetic-site.org/api" }
  expect_failures = [var.qa_public_hostname]
}

run "ip_origin" {
  command = plan
  variables { qa_public_hostname = "127.0.0.1" }
  expect_failures = [var.qa_public_hostname]
}

run "recursive_cloudfront_origin" {
  command = plan
  variables { qa_public_hostname = "dqaweb.cloudfront.net" }
  expect_failures = [var.qa_public_hostname]
}

run "raw_alb_origin" {
  command = plan
  variables { qa_public_hostname = "qa-facade.us-east-1.elb.amazonaws.com" }
  expect_failures = [var.qa_public_hostname]
}

run "empty_dns_label" {
  command = plan
  variables { qa_public_hostname = "ms01..synthetic-site.org" }
  expect_failures = [var.qa_public_hostname]
}

run "placeholder_origin" {
  command = plan
  variables { qa_public_hostname = "api.example.com" }
  expect_failures = [var.qa_public_hostname]
}

run "missing_owner" {
  command = plan
  variables { owner = " " }
  expect_failures = [var.owner]
}
