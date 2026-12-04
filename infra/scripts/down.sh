#!/usr/bin/env bash
# 전부 지운다. 끝나면 반드시 실행한다. 지우지 않으면 시간당 요금이 계속 나간다.
set -euo pipefail

cd "$(dirname "$0")/../terraform"
terraform destroy "$@"

echo
echo "남은 것이 없는지 확인한다(비어 있어야 정상):"
REGION="$(grep -E '^\s*region\s*=' terraform.tfvars 2>/dev/null | head -n1 | sed 's/.*"\(.*\)".*/\1/')"
REGION="${REGION:-ap-northeast-2}"
aws ecs list-clusters --region "$REGION" --query 'clusterArns[?contains(@, `studyroom`)]' --output text
aws rds describe-db-instances --region "$REGION" --query 'DBInstances[?starts_with(DBInstanceIdentifier, `studyroom`)].DBInstanceIdentifier' --output text
aws elasticache describe-replication-groups --region "$REGION" --query 'ReplicationGroups[?starts_with(ReplicationGroupId, `studyroom`)].ReplicationGroupId' --output text
aws elbv2 describe-load-balancers --region "$REGION" --query 'LoadBalancers[?starts_with(LoadBalancerName, `studyroom`)].LoadBalancerName' --output text
