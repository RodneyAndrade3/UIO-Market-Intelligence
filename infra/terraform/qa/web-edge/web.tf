module "web" {
  source      = "../../modules/demo-private-bucket"
  bucket_name = "uio-qa-${var.expected_account_id}-web"
  kms_key_arn = null # SSE-S3 for static assets, as in demo/session.
  depends_on  = [data.aws_caller_identity.current]
}

resource "aws_cloudfront_origin_access_control" "web" {
  name                              = "uio-qa-web"
  origin_access_control_origin_type = "s3"
  signing_behavior                  = "always"
  signing_protocol                  = "sigv4"
  depends_on                        = [data.aws_caller_identity.current]
}

resource "aws_cloudfront_function" "spa" {
  name       = "uio-qa-web-spa"
  runtime    = "cloudfront-js-2.0"
  comment    = "Serve the QA web entry point on client routes only"
  publish    = true
  code       = file("${path.module}/spa.js")
  depends_on = [data.aws_caller_identity.current]
}

resource "aws_cloudfront_distribution" "web" {
  enabled             = true
  price_class         = "PriceClass_100"
  default_root_object = "index.html"
  comment             = "UIO QA web and MS-01"

  origin {
    origin_id                = "uio-qa-web"
    domain_name              = module.web.regional_domain_name
    origin_access_control_id = aws_cloudfront_origin_access_control.web.id
  }

  origin {
    origin_id   = "uio-qa-ms01"
    domain_name = var.qa_public_hostname
    custom_origin_config {
      http_port              = 80 # Required by the provider even with https-only.
      https_port             = 443
      origin_protocol_policy = "https-only"
      origin_ssl_protocols   = ["TLSv1.2"]
    }
  }

  default_cache_behavior {
    target_origin_id       = "uio-qa-web"
    viewer_protocol_policy = "redirect-to-https"
    allowed_methods        = ["GET", "HEAD"]
    cached_methods         = ["GET", "HEAD"]
    cache_policy_id        = "658327ea-f89d-4fab-a63d-7e88639e58f6" # Managed-CachingOptimized
    compress               = true
    function_association {
      event_type   = "viewer-request"
      function_arn = aws_cloudfront_function.spa.arn
    }
  }

  # Exact /api and descendants only. Forward the original URI to the host-based ALB listener.
  dynamic "ordered_cache_behavior" {
    for_each = ["/api", "/api/*"]
    content {
      path_pattern             = ordered_cache_behavior.value
      target_origin_id         = "uio-qa-ms01"
      viewer_protocol_policy   = "https-only"
      allowed_methods          = ["GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE"]
      cached_methods           = ["GET", "HEAD"]
      cache_policy_id          = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad" # Managed-CachingDisabled
      origin_request_policy_id = "b689b0a8-53d0-40ab-baf2-68738e2966ac" # Managed-AllViewerExceptHostHeader
    }
  }

  restrictions {
    geo_restriction { restriction_type = "none" }
  }

  viewer_certificate { cloudfront_default_certificate = true }
}

resource "aws_s3_bucket_policy" "web" {
  bucket = module.web.name
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "DenyInsecureTransport"
      Effect    = "Deny"
      Principal = "*"
      Action    = "s3:*"
      Resource  = [module.web.arn, "${module.web.arn}/*"]
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
      }, {
      Sid       = "AllowDistributionRead"
      Effect    = "Allow"
      Principal = { Service = "cloudfront.amazonaws.com" }
      Action    = "s3:GetObject"
      Resource  = "${module.web.arn}/*"
      Condition = { StringEquals = { "AWS:SourceArn" = aws_cloudfront_distribution.web.arn } }
    }]
  })
}

output "web_bucket" {
  description = "Private QA bucket for the verified web bundle."
  value       = module.web.name
}

output "distribution_id" {
  description = "CloudFront distribution ID for QA publication and invalidation."
  value       = aws_cloudfront_distribution.web.id
}

output "web_domain" {
  description = "CloudFront domain name for the QA web client, without a URL scheme."
  value       = aws_cloudfront_distribution.web.domain_name
}
