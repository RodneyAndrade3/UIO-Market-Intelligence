module "web" {
  source      = "../../modules/demo-private-bucket"
  bucket_name = "uio-main-${var.expected_account_id}-web"
  kms_key_arn = null # Public static assets use SSE-S3 at rest. Runtime and recovery use the main data key.
}

resource "aws_cloudfront_origin_access_control" "preview" {
  count                             = var.enable_web_preview ? 1 : 0
  name                              = "uio-main-web"
  origin_access_control_origin_type = "s3"
  signing_behavior                  = "always"
  signing_protocol                  = "sigv4"
}

resource "aws_cloudfront_distribution" "preview" {
  count               = var.enable_web_preview ? 1 : 0
  enabled             = true
  price_class         = "PriceClass_100"
  default_root_object = "index.html"

  origin {
    domain_name              = module.web.regional_domain_name
    origin_id                = "uio-main-web"
    origin_access_control_id = aws_cloudfront_origin_access_control.preview[0].id
  }

  default_cache_behavior {
    target_origin_id       = "uio-main-web"
    viewer_protocol_policy = "redirect-to-https"
    allowed_methods        = ["GET", "HEAD"]
    cached_methods         = ["GET", "HEAD"]
    cache_policy_id        = "658327ea-f89d-4fab-a63d-7e88639e58f6" # AWS managed CachingOptimized.
    compress               = true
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
    Statement = concat([{
      Effect    = "Deny"
      Principal = "*"
      Action    = "s3:*"
      Resource  = [module.web.arn, "${module.web.arn}/*"]
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
      }], [for distribution in aws_cloudfront_distribution.preview : {
      Effect    = "Allow"
      Principal = { Service = "cloudfront.amazonaws.com" }
      Action    = "s3:GetObject"
      Resource  = "${module.web.arn}/*"
      Condition = { StringEquals = { "AWS:SourceArn" = distribution.arn } }
    }])
  })
}
