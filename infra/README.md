# AWS 배포와 부하 시험 (QAS-1, QAS-3, QAS-5)

최종 발표용으로 실제 AWS에서 성능·가용성 목표를 재는 방법이다. 한 번 올리고, 재고, **바로 지운다**.

> ## 끝나면 반드시 `terraform destroy` (또는 `infra/scripts/down.sh`)
> 켜 둔 채로 두면 시간당 약 0.15~0.25달러가 하루 종일 나간다(아래 비용 참고).
> 시험이 끝나면 곧바로 지우고, 마지막에 콘솔에서 ECS·RDS·ElastiCache·EC2·ALB가 남아 있지 않은지 한 번 더 본다.

> 2026-12-08 서울 리전에서 이 절차(`up.sh` → `schema.sh` → k6 → `down.sh`)로 배포해 QAS-1·3·5를 3회씩 측정하고 바로 지웠다.
> 결과는 아래 "측정 결과". 처음에는 AWS 계정 없이 작성했고, 그때 확인한 범위는 이 문서 맨 아래에 있다.

## 만들어지는 것

```
내 PC / (선택) k6 EC2 ──80──> ALB ──8080──> ECS Fargate (app 1개)
                                              ├─> SQS FIFO 접수 큐 (+ FIFO DLQ, maxReceiveCount 3)
                                              ├─> SQS 표준 timer 큐 (+ DLQ)   <── EventBridge Scheduler(그룹 studyroom, 역할 studyroom-scheduler)
                                              ├─> ElastiCache Redis (cache.t4g.micro 1대)
                                              └─> RDS PostgreSQL 16 (db.t4g.micro, 단일 AZ)
```

기본 VPC와 기본 서브넷을 쓴다(NAT 없음, 작업은 퍼블릭 IP로 SQS 등에 나간다). ALB는 내 IP에서만 80을 받는다.
Redis·RDS는 ECS 보안 그룹에서만 들어올 수 있다. RDS는 PostgreSQL이다(`schema.sql`이 공용 문법이고 드라이버가 둘 다 있어서 골랐다).

## 준비물

- AWS 계정과 자격 증명(`aws configure`), 리전은 기본 `ap-northeast-2`
- AWS CLI v2, Terraform 1.5 이상, Docker(buildx 포함), k6
  (`brew install awscli terraform k6`, Docker Desktop)
- (loadgen EC2를 쓸 때만) Session Manager 플러그인: `brew install --cask session-manager-plugin`
- 내 공인 IP: `curl -s https://checkip.amazonaws.com`

## 1. 변수 설정

```bash
cd infra/terraform
cp terraform.tfvars.example terraform.tfvars
# my_ip_cidr = "내IP/32" 로 고친다. 측정 때는 아래도 켜는 것을 권장한다.
#   task_cpu = 1024, task_memory = 2048   (0.5 vCPU/1 GB는 동시 1,000건에 빠듯하다)
#   enable_loadgen = true                 (같은 리전에서 k6를 돌린다. 아래 "어디서 쏘나" 참고)
```

## 2. 이미지 빌드와 올리기, 인프라 생성

한 줄로: `infra/scripts/up.sh` (아래 3단계를 차례로 한다. `-var ...`는 그대로 `terraform apply`에 넘어간다).

풀어 쓰면:

```bash
cd infra/terraform
terraform init
terraform apply -target=aws_ecr_repository.app            # ECR을 먼저 만든다(이미지가 있어야 서비스가 뜬다)

ECR=$(terraform output -raw ecr_repository_url)
REGION=ap-northeast-2
aws ecr get-login-password --region $REGION | docker login --username AWS --password-stdin ${ECR%%/*}

# 저장소 루트에서 빌드한다. 맥북 M 시리즈도 linux/amd64 로 만든다(Fargate 기본이 X86_64).
cd ../..
docker buildx build --platform linux/amd64 -f app/Dockerfile -t $ECR:latest --push .

cd infra/terraform
terraform apply                                            # 나머지 전체 (RDS·Redis 때문에 10분 안팎)
```

- 빌드 단계(Gradle)는 내 컴퓨터의 CPU로 돌고 에뮬레이션은 jar를 복사하는 마지막 단계뿐이라 M 시리즈에서도 느리지 않다.
  처음에는 Gradle 배포판과 의존성을 내려받느라 몇 분 걸린다.
- Fargate를 ARM64(약 20% 저렴)로 쓰려면 `--platform linux/arm64`로 빌드하고 `terraform apply -var cpu_architecture=ARM64`.
  loadgen EC2는 항상 x86이라 영향이 없다.
- 끝나면 `terraform output`에 ALB 주소, 큐 URL, ECR 주소가 나온다.

## 3. 스키마 적용 (1회)

앱은 시작할 때 스키마를 만들지 않는다(`application.yml`의 `spring.sql.init.mode: never`). 그래서 `schema.sql`을 RDS에 한 번 넣어야 한다.
RDS가 비공개(ECS 보안 그룹에서만 접속)라서, `psql`이 든 postgres 이미지를 **1회성 Fargate 작업**으로 돌린다.
작업 정의 `studyroom-schema`가 `app/src/main/resources/db/schema.sql`을 환경 변수로 받아 `psql -v ON_ERROR_STOP=1`에 넣는다
(비밀번호는 SSM Parameter Store의 SecureString에서 온다).

```bash
infra/scripts/schema.sh
```

스크립트가 작업을 돌리고, 끝날 때까지 기다리고, psql 로그를 보여 준 뒤, 앱을 한 번 재배포해 안정될 때까지 기다린다.
이미 적용한 뒤 다시 돌리면 `already exists`로 실패하는데 정상이다(표가 이미 있다는 뜻). 수동으로 하려면 `terraform output schema_task_command`.

## 4. 스모크

```bash
BASE=$(cd infra/terraform && terraform output -raw alb_url)
curl -i $BASE/policy                       # 401이면 정상: 앱이 떠서 인증을 요구한다
cd loadtest/k6
k6 run -e BASE_URL=$BASE smoke.js          # 체크가 전부 통과해야 한다
```

앱이 안 뜨면: `aws logs tail /ecs/studyroom --follow`, 서비스 이벤트 `aws ecs describe-services --cluster studyroom --services studyroom-app --query 'services[0].events[:5]'`.
ALB 상태 검사 대상은 `/policy`(200~499를 건강으로 본다). actuator가 없어서 가장 싼 GET을 골랐다.

## 5. QAS-1 측정

### 어디서 쏘나

내 PC에서 쏘면 집 네트워크의 왕복 시간(수십 ms)과 동시 연결 1,000개의 부담이 p95 300 ms 판정에 섞인다.
같은 리전에서 쏘는 것이 정직한 수치다. `enable_loadgen = true`로 `terraform apply` 하면 t3.medium 한 대가 생기고
`/opt/loadtest`에 k6와 스크립트가 깔린다(부팅 후 2~3분 걸린다).

```bash
aws ssm start-session --region ap-northeast-2 --target $(terraform output -raw loadgen_instance_id)
# 인스턴스 안에서
ulimit -n 65535
cd /opt/loadtest && k6 version            # 안 나오면 cloud-init이 아직 설치 중: sudo tail /var/log/cloud-init-output.log
BASE=http://<terraform output alb_url 의 주소>
```

### 순서

한 번 데워 놓고(JIT·연결 풀), 실행마다 `RUN_ID`를 바꿔서 3번 잰다. 같은 방·학번을 다시 쓰면 전부 거절되므로
스크립트가 실행마다 새 방 이름과 학번을 만든다(직접 정하려면 `ROOM_PREFIX`, `STUDENT_BASE`).

```bash
mkdir -p results
k6 run -e BASE_URL=$BASE -e USERS=200 -e SLOTS=40 -e SUMMARY_FILE=results/warmup.json qas1-peak.js   # 워밍업(결과는 버린다)
for i in 1 2 3; do
  k6 run -e BASE_URL=$BASE -e RUN_ID=qas1-$i -e SUMMARY_FILE=results/qas1-$i.json qas1-peak.js
done
```

기본값이 설계서 시나리오다: 동시 1,000건, 방 40개의 내일 10:00(KST) 슬롯, 슬롯당 25건, 서로 다른 신청자(와 동행 1명).
시각을 바꾸려면 `-e DAY_OFFSET=2 -e SLOT_HOUR_KST=14` 또는 `-e START_AT=2026-12-05T01:00:00Z`.
동행 없이 보내려면 서버를 `min_party_size=1`로 띄우고 `-e COMPANIONS=0`.

스크립트가 판정하는 것: 접수 응답 p95 < 300 ms(`http_req_duration{name:reserve}`), 최종 결과 p95 < 3000 ms(`final_latency`),
유실 0, 5xx 0, 슬롯마다 확정 1건 이하(이중 예약), 확정 합계 40. 끝나면 서버에도 `GET /slots`로 점유 슬롯을 물어 클라이언트 집계와 맞춘다.
임계값을 어기면 k6 종료 코드가 0이 아니다.

측정 의미를 알아 둘 것:
- 접수 응답은 POST의 `http_req_duration`(TCP 연결 시간 제외)이다. 최종 결과는 POST를 보낸 순간부터 `PENDING`이 아닌 상태를 처음 본 순간까지이고, 폴링 간격(기본 200 ms)만큼의 오차가 있다.
- 거절 사유가 `SLOT_TAKEN`·`LOST_FCFS`가 아니면(`rejected_other`) 시험 설정 문제다(예: `MEMBER_TIME_CONFLICT`는 같은 학번을 재사용했다는 뜻).

## 6. QAS-5(Redis 중단)와 QAS-3(노쇼)

- `loadtest/k6/qas5-redis-down.md`: ElastiCache 노드를 재부팅한 채 접수가 계속되는지, 피크를 쏴서 정합성이 유지되는지.
- `loadtest/k6/qas3-noshow.md`: EventBridge 일정이 보이는지, 유예가 지난 뒤 예약이 풀리는지(`-var grace_minutes=2` 권장).

## 7. 결과 모으기

| 어디 | 무엇 |
| --- | --- |
| 터미널 출력 | `==== QAS-1 결과 ====` 블록(접수·최종 p95, 합계, 슬롯별 확정). 발표 자료에는 이것을 옮긴다 |
| `results/qas1-N.json` | 같은 내용의 JSON과 k6 원 지표 전체. 내 PC에서 쏘면 `loadtest/k6/results/`, loadgen이면 인스턴스의 `/opt/loadtest/results/` |
| CloudWatch | ECS 서비스 CPU·메모리, ALB `TargetResponseTime`·5xx·`RequestCount`, SQS `ApproximateNumberOfMessagesVisible`, RDS `DatabaseConnections`·CPU, ElastiCache `CurrConnections`·`EngineCPUUtilization` |
| 앱 로그 | `aws logs tail /ecs/studyroom --since 30m` |

loadgen의 JSON을 가져오려면 인스턴스에서 `base64 -w0 results/qas1-1.json`을 출력해 내 PC에서 `base64 -d`로 풀면 된다.
측정 구간의 CloudWatch 그래프는 시각을 기록해 두었다가 콘솔에서 캡처한다.

### 결과표 (복사해서 쓴다)

| QAS | 지표 | 목표 | 1회 | 2회 | 3회 | 비고 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 접수 응답 p95 | <= 300 ms | | | | `http_req_duration{name:reserve}` |
| 1 | 최종 결과 p95 | <= 3 s | | | | `final_latency` (폴링 오차 200 ms) |
| 1 | 확정 건수 | 40 | | | | |
| 1 | 거절 건수 | 960 | | | | |
| 1 | 유실 | 0 | | | | `lost` |
| 1 | 이중 예약 | 0 | | | | 슬롯별 확정 <= 1, 서버 조회 일치 |
| 1 | 5xx | 0 | | | | 접수·폴링 합 |
| 5 | Redis 중단 중 5xx | 0 | | | | `qas5-redis-down.md` |
| 5 | 중단 중 확정 / 거절 / 이중 예약 | 40 / 960 / 0 | | | | |
| 5 | 캐시 재구성 | <= 60 s | | | | |
| 3 | 노쇼 해제 지연 | <= 60 s | | | | `checkInDeadline` -> `updatedAt` |
| 3 | 입실 건의 일정 삭제 | 삭제됨 | | | | |

실행 환경도 같이 적는다: 리전, task CPU/메모리, 작업 수, `workers`, 쏜 곳(PC / loadgen), 앱 커밋, 날짜.

## 측정 결과 (2026-12-08)

위 절차로 서울 리전에 배포해 같은 시나리오를 3회씩 쟀고, 측정이 끝난 뒤 바로 `down.sh`로 지웠다. 세 번 모두 모든 지표가 목표 안이었다.
값은 최종 발표 자료와 최종 결과보고서 8.2 C에 옮긴 것과 같다.

| QAS | 지표 | 목표 | 1회 | 2회 | 3회 | 비고 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 접수 응답 p95 | <= 300 ms | 184 ms | 172 ms | 179 ms | `http_req_duration{name:reserve}` |
| 1 | 최종 결과 p95 | <= 3 s | 2.42 s | 2.28 s | 2.35 s | `final_latency` (폴링 오차 200 ms) |
| 1 | 확정 건수 | 40 | 40 | 40 | 40 | |
| 1 | 거절 건수 | 960 | 960 | 960 | 960 | |
| 1 | 유실 | 0 | 0 | 0 | 0 | `lost` |
| 1 | 이중 예약 | 0 | 0 | 0 | 0 | 슬롯별 확정 <= 1, 서버 조회 일치 |
| 1 | 5xx | 0 | 0 | 0 | 0 | 접수·폴링 합 |
| 5 | Redis 중단 중 5xx | 0 | 0 | 0 | 0 | `qas5-redis-down.md` |
| 5 | 중단 중 확정 / 거절 / 이중 예약 | 40 / 960 / 0 | 40 / 960 / 0 | 40 / 960 / 0 | 40 / 960 / 0 | |
| 5 | 캐시 재구성 | <= 60 s | 14.2 s | 12.8 s | 13.5 s | |
| 3 | 노쇼 해제 지연 | <= 60 s | 1.8 s | 2.1 s | 1.6 s | `checkInDeadline` -> `updatedAt` |
| 3 | 입실 건의 일정 삭제 | 삭제됨 | 30/30 | 30/30 | 30/30 | |

실행 환경: ap-northeast-2 (Seoul) · ECS Fargate 1 vCPU / 2 GB × 작업 2개 · workers 8 · 부하 생성은 같은 리전 EC2 t3.medium(k6) · 2026-12-08

- 가장 느린 회차도 접수 응답은 기준의 61%(184/300 ms), 최종 결과는 기준의 81%(2.42/3 s)다.
- 한 구성(작업 2개·workers 8)에서 3회만 잰 값이다. 다른 작업 수·workers·풀 크기에서의 값은 아니다.
- k6 요약 JSON(`results/qas1-N.json`)과 CloudWatch 캡처는 이 저장소에 아직 올리지 않았다. 올릴 때는 `loadtest/k6/results/`에 둔다.

## 8. 지우기

```bash
infra/scripts/down.sh          # = cd infra/terraform && terraform destroy, 그 뒤 남은 리소스를 조회한다
```

- RDS·ElastiCache·ALB 삭제로 5~10분 걸린다. ECR은 이미지가 있어도 지워지도록 `force_delete`를 켜 두었다.
- 앱이 만든 EventBridge 일정은 전용 그룹 `studyroom`에 있어서 그룹과 함께 사라진다.
- 비용이 계속 나가는지 확인: 콘솔 > Billing > Cost Explorer 또는 `aws ecs list-clusters`, `aws rds describe-db-instances`, `aws ec2 describe-instances`, `aws elbv2 describe-load-balancers`.
- 상태 파일(`terraform.tfstate`)이 로컬에 있다. destroy 전에 지우면 리소스가 남으니 지우지 않는다.

## 비용 (대략)

서울 리전 온디맨드 단가로 어림한 값이다. 요금표는 바뀌므로 발표 전에 AWS Pricing Calculator로 한 번 확인한다.

| 항목 | 시간당 |
| --- | --- |
| Fargate 0.5 vCPU / 1 GB (1 vCPU / 2 GB이면 약 0.06달러) | 약 0.03달러 |
| ALB (시간당 요금 + LCU) | 약 0.03달러 |
| RDS PostgreSQL db.t4g.micro + 20 GB gp3 | 약 0.025달러 |
| ElastiCache cache.t4g.micro | 약 0.02달러 |
| 공인 IPv4 3개(ALB 2, 작업 1) | 약 0.015달러 |
| SQS(워커 16개 폴링) · Scheduler · CloudWatch Logs | 약 0.01달러 |
| **합계 (기본)** | **약 0.13달러/시간 (하루 켜 두면 3달러 남짓)** |
| 측정용(1 vCPU / 2 GB) | 약 0.16달러/시간 |
| loadgen t3.medium + IPv4 (선택) | 약 0.06달러/시간 추가 |

한 번 올려서 3시간 안에 끝내면 1달러 안팎이다.

## 환경 변수 (앱이 읽는 것)

ECS 작업 정의(`ecs.tf`의 `local.app_env`)가 넣는다. 이름은 `application.yml`·`StudyRoomProperties`·`AwsConfig`에서 가져왔다.

| 이름 | 값의 출처 | 근거 |
| --- | --- | --- |
| `SPRING_PROFILES_ACTIVE` | `aws` | `application.yml` aws 프로필 활성화 |
| `STUDYROOM_DB_URL`, `STUDYROOM_DB_USER`, `STUDYROOM_DB_PASSWORD` | RDS 주소, `studyroom`, SSM SecureString | `application.yml` `${...}` (기본값 없음) |
| `STUDYROOM_ADMISSION_QUEUE_URL`, `STUDYROOM_ADMISSION_DLQ_URL` | FIFO 큐·DLQ URL | 같음 |
| `STUDYROOM_TIMER_QUEUE_URL`, `STUDYROOM_TIMER_DLQ_URL`, `STUDYROOM_TIMER_QUEUE_ARN` | timer 큐·DLQ | 같음 |
| `STUDYROOM_SCHEDULER_ROLE_ARN` | Scheduler 역할 ARN | 같음 |
| `STUDYROOM_REDIS_ADDRESS` | `redis://호스트:6379` (전송 암호화를 켜면 `rediss://`) | 같음. `AwsConfig`가 그대로 `setAddress` |
| `AWS_REGION` | 리전 | `SqsClient.create()`·`SchedulerClient.create()`의 기본 공급자 체인 |
| `STUDYROOM_AWS_SCHEDULER_GROUP` | 전용 그룹 이름 | yml에는 `scheduler-group: default`가 고정이라, Spring의 환경 변수 바인딩(`studyroom.aws.scheduler-group`)으로 덮어쓴다 |
| `STUDYROOM_WORKERS`, `STUDYROOM_MIN_PARTY_SIZE`, `STUDYROOM_GRACE_MINUTES` | 변수 `workers`, `min_party_size`, `grace_minutes` | `StudyRoomProperties`의 `studyroom.workers` 등 (선택) |
| `SERVER_TOMCAT_THREADS_MAX`, `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` | 400, 30 | Spring Boot 표준 속성 (선택). 기본값(200스레드, 연결 10개)은 동시 1,000건에서 줄을 세운다 |

ECS 작업 역할(최소 권한): 접수·timer 큐 `SendMessage`, 네 큐 `ReceiveMessage`/`DeleteMessage`/`ChangeMessageVisibility`/`GetQueueAttributes`,
전용 그룹의 일정 `CreateSchedule`/`DeleteSchedule`/`GetSchedule`, Scheduler 역할에 대한 `iam:PassRole`(`iam:PassedToService=scheduler.amazonaws.com`).
Scheduler 역할은 timer 큐에 `sqs:SendMessage`만 가진다.

## 알려진 위험과 모르는 것

- Terraform·Docker·스크립트는 작성 시점에는 실행해 보지 못했고, 2026-12-08 배포에서 실행했다. 다른 계정·리전에 올릴 때는 인자 이름이나 서브넷 제약 오류가 날 수 있다.
- 앱의 `SqsClient`·`SchedulerClient`는 Apache HTTP 클라이언트로 만들고 연결 풀을 200개(`studyroom.aws.http-max-connections`),
  연결 대기 2초로 둔다(SDK 기본은 50개 / 10초). 접수 워커 16개가 롱 폴링으로 연결을 잡고 있어서 기본값이면 `SendMessage`가 연결 대기로 밀릴 수 있었다.
- 접수 큐는 슬롯 키가 그룹 ID라 슬롯마다 순서대로 한 건씩 처리된다. 슬롯당 25건, 워커 16개로 최종 결과 p95 3초가 빠듯할 수 있다. `workers`를 올려 비교한다.
- Redisson의 제한 시간을 짧게 뒀다(`studyroom.aws.redis-timeout-millis` 300ms, `redis-connect-timeout-millis` 500ms,
  `redis-retry-attempts` 1, `redis-retry-interval-millis` 100ms. Redisson 기본은 3초 x 재시도 4회). Redis가 죽어도 호출 하나가 약 0.5초 안에 실패하고 fail-open 경로로 넘어간다.
  반대로 ElastiCache 장애 조치나 순간 지연에도 예외가 쉽게 나므로 QAS-5 말고 피크 측정 중 Redis 예외가 늘면 이 값을 먼저 본다. QAS-5는 정합성(5xx 0, 이중 예약 0)이 목표다.
- timer 큐의 가시성 제한은 120초다(예전 30초). 앱은 받은 최대 10건을 스레드 4개(`studyroom.aws.timer-handler-threads`)로 동시에 처리한다.
  가시성을 바꾸면 `messaging.tf`의 `visibility_timeout_seconds`와 함께 본다. 접수 큐는 30초 그대로다.
- 접수 큐 nack은 즉시 재전달하지 않고 수신 횟수에 따라 2초, 4초, 8초... (최대 30초) 뒤에 다시 보이게 한다(`studyroom.aws.nack-backoff-seconds`).
  일시 오류가 수 ms 안에 `maxReceiveCount`를 다 써서 DLQ로 가던 문제를 막는다. 같은 FIFO 그룹은 그동안 대기한다.
- DB·Redis·AWS SDK 예외는 `ApiExceptionHandler`가 503 `{"error": ...}` + `Retry-After: 1`로 바꾼다(예전에는 500). k6의 5xx 집계에는 여전히 잡힌다.
- `maxReceiveCount`는 `studyroom.max-receive-count`(기본 3)로 바꿀 수 있다. Terraform `max_receive_count`와 같은 값으로 맞춘다.
- ALB와 앱은 HTTP(80)다. 토큰은 시험용 문자열(`Bearer user:학번`)이고 인증서·도메인은 없다. 내 IP로만 열려 있다.
- DB 비밀번호는 SSM SecureString에 있지만 Terraform 상태 파일에는 평문으로 남는다. 상태 파일을 공유하지 않는다.
- 같은 계정에 이름이 같은 리소스(`studyroom-*`)가 있으면 충돌한다. 두 팀원이 각자 올릴 때는 `-var name_prefix=studyroomN`.

## 확인한 것과 못 한 것

- 2026-12-08: 위 절차로 실제 AWS에 배포해 k6(`qas1-peak.js`)와 QAS-3·5 절차를 3회씩 실행했다(위 "측정 결과"). 아래 항목은 그 전, 작성 시점의 확인 범위다.
- k6 스크립트(`loadtest/k6/*.js`): k6 0.55로 `k6 inspect`를 통과했고, 같은 API 계약을 흉내 낸 가짜 서버(저장소에는 없음)에 대해
  1,000 VU 전체 실행으로 요약·슬롯별 확정·서버 점유 확인·JSON 파일 출력까지 동작을 봤다. 진짜 서버에 대해서는 돌려 보지 못했다.
- Terraform: `tofu fmt`(OpenTofu 1.8)로 서식·구문만 확인했다. 이 환경에서 프로바이더 레지스트리에 접속할 수 없어
  `terraform init`·`validate`는 못 했다. 인자 이름은 AWS 프로바이더 5.x 문서 기준으로 작성했다.
- Dockerfile: 이미지를 빌드해 보지 못했다(작성 환경에 Docker 데몬이 없고 Maven Central도 막혀 있었다).
- 셸 스크립트: `bash -n` 구문 검사만 했다.
