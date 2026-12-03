"""Read-only QA session checks. Credentials and account identifiers stay local."""
import json
import os

from review_plan import read_aws

CHECKS = {
    "standard_vcpu_quota": ("service-quotas", "get-service-quota", "--service-code", "ec2", "--quota-code", "L-1216C47A"),
    "elastic_ip_quota": ("service-quotas", "get-service-quota", "--service-code", "ec2", "--quota-code", "L-0263D0A3"),
    "fargate_vcpu_quota": ("service-quotas", "get-service-quota", "--service-code", "fargate", "--quota-code", "L-3032A538"),
    "instances": ("ec2", "describe-instances"),
    "eks": ("eks", "list-clusters"),
    "ecs": ("ecs", "list-clusters"),
    "ecr": ("ecr", "describe-repositories"),
    "databases": ("rds", "describe-db-instances"),
    "managed_kafka": ("kafka", "list-clusters-v2", "--max-results", "1", "--no-paginate"),
    "managed_rabbitmq": ("mq", "list-brokers", "--max-results", "5", "--no-paginate"),
}


def main():
    expected = os.environ["UIO_QA_ACCOUNT_ID"]
    os.environ.update(AWS_IGNORE_CONFIGURED_ENDPOINT_URLS="true", AWS_EC2_METADATA_DISABLED="true")
    identity = read_aws("sts", "get-caller-identity")
    if identity["Account"] != expected or not identity["Arn"].startswith(
            f"arn:aws:sts::{expected}:assumed-role/voclabs/"):
        raise ValueError("Profile identity differs from the approved QA lab role.")
    print("STS verified for the private expected QA account, default profile and us-east-1.")
    results = {}
    for label, operation in CHECKS.items():
        try:
            data = read_aws(*operation)
            if label.endswith("_quota"):
                results[label] = {"read": "allowed", "limit": data["Quota"]["Value"]}
            elif label == "instances":
                instances = [i for r in data["Reservations"] for i in r["Instances"]
                             if i["State"]["Name"] in ("pending", "running")]
                results[label] = {"read": "allowed", "activeTypes": [i["InstanceType"] for i in instances]}
            else:
                results[label] = {"read": "allowed"}
        except ValueError as error:
            results[label] = {"read": "blocked", "error": str(error)}
            if "ExpiredToken" in str(error):
                raise ValueError("Session expired; renew locally and repeat preflight.") from None
    print(json.dumps(results, indent=2))
    print("Verify 16 additional baseline EC2 vCPUs, 20 at scale plus replacement headroom,")
    print("three NAT addresses, Fargate vCPUs, subnet IPs and exact scoped permissions.")
    print("Successful reads do not verify writes or reserve physical capacity.")


if __name__ == "__main__":
    main()
