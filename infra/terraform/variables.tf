variable "region" {
  description = "AWS 리전"
  type        = string
  default     = "ap-northeast-2"
}

variable "name_prefix" {
  description = "모든 리소스 이름 앞에 붙는 접두사"
  type        = string
  default     = "studyroom"
}

variable "my_ip_cidr" {
  description = "ALB(80)에 접속을 허용할 내 공인 IP. 예: 203.0.113.7/32 (curl -s https://checkip.amazonaws.com)"
  type        = string

  validation {
    condition     = can(cidrnetmask(var.my_ip_cidr)) && var.my_ip_cidr != "0.0.0.0/0"
    error_message = "my_ip_cidr은 a.b.c.d/32 형식이어야 하고 0.0.0.0/0은 허용하지 않는다."
  }
}

# ---- 앱 (ECS Fargate) ----

variable "image_tag" {
  description = "ECR 이미지 태그"
  type        = string
  default     = "latest"
}

variable "cpu_architecture" {
  description = "Fargate CPU 구조. 이미지를 --platform linux/amd64 로 만들었으면 X86_64, arm64로 만들었으면 ARM64"
  type        = string
  default     = "X86_64"

  validation {
    condition     = contains(["X86_64", "ARM64"], var.cpu_architecture)
    error_message = "X86_64 또는 ARM64."
  }
}

variable "task_cpu" {
  description = "Fargate vCPU 단위(256=0.25, 512=0.5, 1024=1). QAS-1을 잴 때는 1024를 권장"
  type        = number
  default     = 512
}

variable "task_memory" {
  description = "Fargate 메모리(MiB). task_cpu와 가능한 조합이 정해져 있다(512 CPU는 1024~4096, 1024 CPU는 2048~8192)"
  type        = number
  default     = 1024
}

variable "desired_count" {
  description = "앱 작업 수. 0이면 서비스만 만들어 두고 띄우지 않는다"
  type        = number
  default     = 1
}

variable "workers" {
  description = "배정 워커 수(STUDYROOM_WORKERS). 설계값은 16"
  type        = number
  default     = 16
}

variable "min_party_size" {
  description = "신청자 포함 최소 인원(STUDYROOM_MIN_PARTY_SIZE). 팀 결정은 2. 부하 시험 스크립트는 동행 1명을 같이 보내므로 2로 둬도 된다"
  type        = number
  default     = 2
}

variable "grace_minutes" {
  description = "노쇼 유예 분(STUDYROOM_GRACE_MINUTES). 팀 결정은 10. QAS-3 시연에서는 2로 줄이면 빨리 끝난다"
  type        = number
  default     = 10
}

variable "tomcat_threads" {
  description = "Tomcat 최대 스레드(SERVER_TOMCAT_THREADS_MAX). 기본 200은 동시 1,000건에서 줄을 세우기 쉬워 올린다"
  type        = number
  default     = 400
}

variable "db_pool_size" {
  description = "HikariCP 최대 연결 수(SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE). db.t4g.micro의 max_connections(약 80~110) 안에서 정한다"
  type        = number
  default     = 30
}

# ---- 데이터 계층 ----

variable "db_instance_class" {
  description = "RDS 인스턴스 종류"
  type        = string
  default     = "db.t4g.micro"
}

variable "redis_node_type" {
  description = "ElastiCache 노드 종류(단일 노드)"
  type        = string
  default     = "cache.t4g.micro"
}

variable "redis_transit_encryption" {
  description = "ElastiCache 전송 중 암호화. true면 앱 주소가 rediss:// 로 만들어진다"
  type        = bool
  default     = false
}

# ---- 부하 발생기(선택) ----

variable "enable_loadgen" {
  description = "true면 같은 리전에 k6를 돌릴 작은 EC2를 만든다. 집 네트워크의 왕복 시간이 p95에 섞이는 것을 막으려면 켜는 것이 좋다"
  type        = bool
  default     = false
}

variable "loadgen_instance_type" {
  description = "부하 발생기 EC2 종류. VU 1,000개에는 메모리 4GB 정도가 필요하다"
  type        = string
  default     = "t3.medium"
}
