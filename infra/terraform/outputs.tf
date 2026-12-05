output "alb_url" {
  description = "k6와 curl이 접속할 주소 (BASE_URL)"
  value       = "http://${aws_lb.app.dns_name}"
}

output "ecr_repository_url" {
  description = "docker push 대상"
  value       = aws_ecr_repository.app.repository_url
}

output "admission_queue_url" {
  value = aws_sqs_queue.admission.url
}

output "admission_dlq_url" {
  value = aws_sqs_queue.admission_dlq.url
}

output "timer_queue_url" {
  value = aws_sqs_queue.timer.url
}

output "timer_dlq_url" {
  value = aws_sqs_queue.timer_dlq.url
}

output "scheduler_group" {
  description = "노쇼 지연 메시지 일정이 만들어지는 EventBridge Scheduler 그룹"
  value       = aws_scheduler_schedule_group.app.name
}

output "scheduler_role_arn" {
  value = aws_iam_role.scheduler.arn
}

output "log_group" {
  value = aws_cloudwatch_log_group.app.name
}

output "ecs_cluster" {
  value = aws_ecs_cluster.app.name
}

output "ecs_service" {
  value = aws_ecs_service.app.name
}

output "rds_endpoint" {
  value = aws_db_instance.db.address
}

output "redis_address" {
  description = "앱에 들어간 STUDYROOM_REDIS_ADDRESS 값"
  value       = local.redis_address
}

output "redis_node_id" {
  description = "QAS-5: aws elasticache reboot-cache-cluster --cache-cluster-id 에 넣는 값(노드 번호는 0001)"
  value       = "${aws_elasticache_replication_group.redis.replication_group_id}-001"
}

output "schema_task_command" {
  description = "schema.sql을 RDS에 한 번 적용하는 명령(scripts/schema.sh가 같은 일을 한다)"
  value       = <<-EOT
    aws ecs run-task --region ${var.region} --cluster ${aws_ecs_cluster.app.name} --launch-type FARGATE \
      --task-definition ${aws_ecs_task_definition.schema.family} \
      --network-configuration 'awsvpcConfiguration={subnets=[${join(",", local.subnet_ids)}],securityGroups=[${aws_security_group.ecs.id}],assignPublicIp=ENABLED}'
  EOT
}

output "loadgen_instance_id" {
  description = "enable_loadgen=true일 때만. aws ssm start-session --target <id>"
  value       = one(aws_instance.loadgen[*].id)
}

output "subnet_ids" {
  description = "기본 VPC 서브넷(쉼표로 이어서 run-task에 쓴다)"
  value       = join(",", local.subnet_ids)
}

output "ecs_security_group_id" {
  value = aws_security_group.ecs.id
}

output "schema_task_family" {
  value = aws_ecs_task_definition.schema.family
}

output "region" {
  value = var.region
}
