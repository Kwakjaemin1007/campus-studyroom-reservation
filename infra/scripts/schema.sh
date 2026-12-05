#!/usr/bin/env bash
# schema.sql을 RDS에 한 번 적용하고(1회성 Fargate 작업에서 psql 실행), 앱을 다시 띄워 DB를 새로 읽게 한다.
# 이미 적용했다면 "already exists" 로 실패한다. 그 경우는 정상이다(표가 이미 있다는 뜻).
set -euo pipefail

cd "$(dirname "$0")/../terraform"
REGION="$(terraform output -raw region)"
CLUSTER="$(terraform output -raw ecs_cluster)"
SERVICE="$(terraform output -raw ecs_service)"
FAMILY="$(terraform output -raw schema_task_family)"
SUBNETS="$(terraform output -raw subnet_ids)"
SG="$(terraform output -raw ecs_security_group_id)"

TASK_ARN="$(aws ecs run-task --region "$REGION" --cluster "$CLUSTER" --launch-type FARGATE \
  --task-definition "$FAMILY" \
  --network-configuration "awsvpcConfiguration={subnets=[$SUBNETS],securityGroups=[$SG],assignPublicIp=ENABLED}" \
  --query 'tasks[0].taskArn' --output text)"
echo "스키마 작업 시작: $TASK_ARN"
aws ecs wait tasks-stopped --region "$REGION" --cluster "$CLUSTER" --tasks "$TASK_ARN"

EXIT_CODE="$(aws ecs describe-tasks --region "$REGION" --cluster "$CLUSTER" --tasks "$TASK_ARN" \
  --query 'tasks[0].containers[0].exitCode' --output text)"
echo "--- psql 로그 ---"
aws logs tail "/ecs/$FAMILY" --region "$REGION" --since 15m || true
echo "-----------------"
if [ "$EXIT_CODE" != "0" ]; then
  echo "psql 종료 코드 $EXIT_CODE. 위 로그를 확인한다 (이미 적용했다면 already exists)." >&2
  exit 1
fi

aws ecs update-service --region "$REGION" --cluster "$CLUSTER" --service "$SERVICE" --force-new-deployment >/dev/null
echo "앱을 다시 배포한다. 안정될 때까지 기다린다(몇 분)."
aws ecs wait services-stable --region "$REGION" --cluster "$CLUSTER" --services "$SERVICE"
echo "완료. 확인: curl -i $(terraform output -raw alb_url)/policy   (401이 오면 정상)"
