resource "aws_cloudwatch_log_group" "app" {
  name              = "/ecs/${var.name_prefix}"
  retention_in_days = 7
}

resource "aws_ecs_cluster" "app" {
  name = var.name_prefix
}

locals {
  # 앱이 읽는 환경 변수. 이름의 출처:
  #  - STUDYROOM_DB_*, STUDYROOM_*_QUEUE_*, STUDYROOM_*_DLQ_URL, STUDYROOM_TIMER_QUEUE_ARN,
  #    STUDYROOM_SCHEDULER_ROLE_ARN, STUDYROOM_REDIS_ADDRESS: app/src/main/resources/application.yml 의 aws 프로필 ${...} 자리
  #    (기본값이 없어서 하나라도 빠지면 기동이 실패한다)
  #  - AWS_REGION: AwsConfig가 SqsClient.create()/SchedulerClient.create()로 기본 공급자 체인을 쓴다
  #  - STUDYROOM_AWS_SCHEDULER_GROUP, STUDYROOM_WORKERS, STUDYROOM_MIN_PARTY_SIZE, STUDYROOM_GRACE_MINUTES:
  #    StudyRoomProperties(@ConfigurationProperties "studyroom")의 Spring 관대한 바인딩. yml 값을 덮어쓴다
  #  - SERVER_TOMCAT_THREADS_MAX, SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE: Spring Boot 표준 속성(선택)
  app_env = {
    SPRING_PROFILES_ACTIVE = "aws"
    AWS_REGION             = var.region

    STUDYROOM_DB_URL                           = "jdbc:postgresql://${aws_db_instance.db.address}:5432/${aws_db_instance.db.db_name}"
    STUDYROOM_DB_USER                          = aws_db_instance.db.username
    STUDYROOM_ADMISSION_QUEUE_URL              = aws_sqs_queue.admission.url
    STUDYROOM_ADMISSION_DLQ_URL                = aws_sqs_queue.admission_dlq.url
    STUDYROOM_TIMER_QUEUE_URL                  = aws_sqs_queue.timer.url
    STUDYROOM_TIMER_DLQ_URL                    = aws_sqs_queue.timer_dlq.url
    STUDYROOM_TIMER_QUEUE_ARN                  = aws_sqs_queue.timer.arn
    STUDYROOM_SCHEDULER_ROLE_ARN               = aws_iam_role.scheduler.arn
    STUDYROOM_REDIS_ADDRESS                    = local.redis_address
    STUDYROOM_AWS_SCHEDULER_GROUP              = aws_scheduler_schedule_group.app.name
    STUDYROOM_WORKERS                          = tostring(var.workers)
    STUDYROOM_MIN_PARTY_SIZE                   = tostring(var.min_party_size)
    STUDYROOM_GRACE_MINUTES                    = tostring(var.grace_minutes)
    SERVER_TOMCAT_THREADS_MAX                  = tostring(var.tomcat_threads)
    SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE = tostring(var.db_pool_size)
  }
}

resource "aws_ecs_task_definition" "app" {
  family                   = "${var.name_prefix}-app"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.task_cpu
  memory                   = var.task_memory
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.task.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.cpu_architecture
  }

  container_definitions = jsonencode([
    {
      name         = "app"
      image        = "${aws_ecr_repository.app.repository_url}:${var.image_tag}"
      essential    = true
      portMappings = [{ containerPort = 8080, protocol = "tcp" }]
      environment  = [for k, v in local.app_env : { name = k, value = v }]
      secrets      = [{ name = "STUDYROOM_DB_PASSWORD", valueFrom = aws_ssm_parameter.db_password.arn }]
      # 동시 연결 1,000개(+ DB·Redis·SQS 연결)가 기본 열린 파일 수 제한에 걸리지 않게 한다
      ulimits = [{ name = "nofile", softLimit = 65535, hardLimit = 65535 }]
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.app.name
          "awslogs-region"        = var.region
          "awslogs-stream-prefix" = "app"
        }
      }
    }
  ])
}

resource "aws_ecs_service" "app" {
  name            = "${var.name_prefix}-app"
  cluster         = aws_ecs_cluster.app.id
  task_definition = aws_ecs_task_definition.app.arn
  desired_count   = var.desired_count
  launch_type     = "FARGATE"

  enable_execute_command             = true
  health_check_grace_period_seconds  = 180 # Spring + Redisson 연결 + 워커 기동 시간
  deployment_minimum_healthy_percent = 0
  deployment_maximum_percent         = 100

  network_configuration {
    subnets          = local.subnet_ids
    security_groups  = [aws_security_group.ecs.id]
    assign_public_ip = true
  }

  load_balancer {
    target_group_arn = aws_lb_target_group.app.arn
    container_name   = "app"
    container_port   = 8080
  }

  depends_on = [aws_lb_listener.http]
}

# ---- 스키마 적용용 1회성 작업 ----
# 서비스가 아니다. `aws ecs run-task`로 한 번 돌리고 끝난다(infra/README.md 4단계, scripts/schema.sh).
# schema.sql을 base64로 환경 변수에 넣고 psql로 실행한다. 앱 이미지에는 psql이 없어서 postgres 이미지를 쓴다.

resource "aws_cloudwatch_log_group" "schema" {
  name              = "/ecs/${var.name_prefix}-schema"
  retention_in_days = 7
}

resource "aws_ecs_task_definition" "schema" {
  family                   = "${var.name_prefix}-schema"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 256
  memory                   = 512
  execution_role_arn       = aws_iam_role.execution.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.cpu_architecture
  }

  container_definitions = jsonencode([
    {
      name      = "psql"
      image     = "public.ecr.aws/docker/library/postgres:16-alpine"
      essential = true
      command   = ["sh", "-c", "echo \"$SCHEMA_SQL_B64\" | base64 -d | psql -v ON_ERROR_STOP=1"]
      environment = [
        { name = "SCHEMA_SQL_B64", value = filebase64("${path.module}/../../app/src/main/resources/db/schema.sql") },
        { name = "PGHOST", value = aws_db_instance.db.address },
        { name = "PGPORT", value = "5432" },
        { name = "PGDATABASE", value = aws_db_instance.db.db_name },
        { name = "PGUSER", value = aws_db_instance.db.username },
        { name = "PGSSLMODE", value = "require" },
      ]
      secrets = [{ name = "PGPASSWORD", valueFrom = aws_ssm_parameter.db_password.arn }]
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.schema.name
          "awslogs-region"        = var.region
          "awslogs-stream-prefix" = "schema"
        }
      }
    }
  ])
}
