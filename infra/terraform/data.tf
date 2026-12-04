# Redis(ElastiCache 단일 노드)와 RDS(PostgreSQL). 둘 다 ECS 보안 그룹에서만 들어올 수 있다.
#
# PostgreSQL을 고른 이유: schema.sql이 MySQL·PostgreSQL 공용 문법이고 app/build.gradle에 두 드라이버가 모두 있다.
# 예약 저장소의 중복 키 처리는 트랜잭션 밖에서 DuplicateKeyException을 잡으므로(JdbcReservationRepository.insert)
# PostgreSQL의 "실패한 트랜잭션은 이어 쓸 수 없다" 규칙에 걸리지 않는다.

# ---- Redis ----

resource "aws_elasticache_subnet_group" "redis" {
  name       = "${var.name_prefix}-redis"
  subnet_ids = local.subnet_ids
}

resource "aws_elasticache_replication_group" "redis" {
  replication_group_id = "${var.name_prefix}-redis"
  description          = "studyroom slot lock, slot cache, policy state"

  engine               = "redis"
  engine_version       = "7.1"
  parameter_group_name = "default.redis7"
  node_type            = var.redis_node_type
  port                 = 6379

  # 단일 노드. 복제본·자동 장애 조치 없음(비용). QAS-5는 이 노드를 재부팅해서 시험한다.
  num_cache_clusters         = 1
  automatic_failover_enabled = false
  multi_az_enabled           = false

  transit_encryption_enabled = var.redis_transit_encryption
  at_rest_encryption_enabled = false

  subnet_group_name  = aws_elasticache_subnet_group.redis.name
  security_group_ids = [aws_security_group.redis.id]

  snapshot_retention_limit = 0
  apply_immediately        = true
}

locals {
  # Redisson은 주소의 스킴으로 TLS 여부를 정한다. AwsConfig.redissonClient가 주소를 그대로 setAddress 한다.
  redis_address = "${var.redis_transit_encryption ? "rediss" : "redis"}://${aws_elasticache_replication_group.redis.primary_endpoint_address}:6379"
}

# ---- RDS ----

resource "random_password" "db" {
  length  = 24
  special = false
}

resource "aws_ssm_parameter" "db_password" {
  name  = "/${var.name_prefix}/db-password"
  type  = "SecureString"
  value = random_password.db.result
}

resource "aws_db_subnet_group" "db" {
  name       = "${var.name_prefix}-db"
  subnet_ids = local.subnet_ids
}

resource "aws_db_instance" "db" {
  identifier     = "${var.name_prefix}-db"
  engine         = "postgres"
  engine_version = "16"
  instance_class = var.db_instance_class

  allocated_storage = 20
  storage_type      = "gp3"

  db_name  = "studyroom"
  username = "studyroom"
  password = random_password.db.result

  db_subnet_group_name   = aws_db_subnet_group.db.name
  vpc_security_group_ids = [aws_security_group.rds.id]
  publicly_accessible    = false
  multi_az               = false

  backup_retention_period    = 0
  skip_final_snapshot        = true
  deletion_protection        = false
  apply_immediately          = true
  auto_minor_version_upgrade = false

  lifecycle {
    ignore_changes = [engine_version]
  }
}
