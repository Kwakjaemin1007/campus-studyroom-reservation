#!/usr/bin/env bash
# ECR을 먼저 만들고 → 이미지를 빌드해 올리고 → 나머지 전체를 만든다.
# 사용: infra/scripts/up.sh            (terraform.tfvars에 my_ip_cidr가 있어야 한다)
#       PLATFORM=linux/arm64 infra/scripts/up.sh -var cpu_architecture=ARM64
# 추가 인자는 terraform apply에 그대로 넘어간다(-var ...).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TF="$ROOT/infra/terraform"
PLATFORM="${PLATFORM:-linux/amd64}"

cd "$TF"
terraform init -input=false
terraform apply -auto-approve -input=false -target=aws_ecr_repository.app "$@"

ECR_URL="$(terraform output -raw ecr_repository_url)"
REGION="$(echo "$ECR_URL" | cut -d. -f4)"
echo "ECR: $ECR_URL ($REGION), 플랫폼: $PLATFORM"

aws ecr get-login-password --region "$REGION" | docker login --username AWS --password-stdin "${ECR_URL%%/*}"
docker buildx build --platform "$PLATFORM" -f "$ROOT/app/Dockerfile" -t "$ECR_URL:latest" --push "$ROOT"

terraform apply -auto-approve -input=false "$@"
echo
terraform output alb_url
echo "다음: infra/scripts/schema.sh 로 스키마를 한 번 적용한다."
