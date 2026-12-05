# QAS-5 (가용성): Redis가 죽어도 접수를 계속한다

목표(설계서·README): 캐시가 죽은 채 1,000건을 보내도 5xx 0, 확정 40, 거절 960, 이중 예약 0.
앱 쪽 방어: 슬롯 락은 락 없이 진행(큐의 그룹 배타 전달 + DB 유니크 제약이 막는다), 슬롯 캐시는 조기 거절을 건너뛴다,
정책·시험 기간 상태는 마지막으로 읽은 값을 쓴다(`RedissonSlotLock`, `RedisSlotStatusCache`, `RedisPolicyStores`).

## 왜 보안 그룹을 막지 않고 재부팅하나

ElastiCache는 "중지"가 없다. 보안 그룹 인바운드를 지워도 이미 맺어진 연결은 상태 추적 때문에 끊기지 않아서
Redis가 살아 있는 것처럼 계속 동작한다(새 연결만 막힌다). 그래서 노드를 재부팅한다. 재부팅하면 기존 연결이 끊기고
몇 분간 연결이 거절된다. 단일 노드라 복제본이 없고 AOF도 없어서 재부팅 뒤 Redis는 빈 상태로 돌아온다.

## 준비

```bash
cd infra/terraform
BASE=$(terraform output -raw alb_url)
NODE=$(terraform output -raw redis_node_id)       # 예: studyroom-redis-001
REGION=$(terraform output -raw region)
```

앱이 정상이고 스키마가 적용된 상태(smoke 통과)에서 시작한다.

## 절차

1. 배경 트래픽을 켠다 (다른 터미널, 내내 켜 둔다). 장애 중 접수가 계속되는지 보는 용도다.

   ```bash
   k6 run -e BASE_URL=$BASE -e DURATION=8m -e VUS=2 loadtest/k6/smoke.js
   ```

2. 장애를 낸다.

   ```bash
   aws elasticache reboot-cache-cluster --region $REGION --cache-cluster-id $NODE --cache-node-ids-to-reboot 0001
   aws elasticache describe-cache-clusters --region $REGION --cache-cluster-id $NODE \
     --query 'CacheClusters[0].CacheClusterStatus' --output text      # rebooting cluster nodes 가 보이면 장애 중
   ```

3. 장애 중에 피크를 쏜다. 상태가 `rebooting cluster nodes`인 동안 바로 실행한다. 이 구간에서 지연 목표는 보지 않으므로
   `CHECK_LATENCY=false`로 정합성만 판정한다.

   ```bash
   k6 run -e BASE_URL=$BASE -e RUN_ID=redisdown1 -e CHECK_LATENCY=false \
     -e SUMMARY_FILE=results/qas5-redis-down.json loadtest/k6/qas1-peak.js
   ```

   기대: 확정 40, 거절 960, 유실 0, 5xx 0, 슬롯별 확정 1, "이중 예약 ... PASS". 접수 지연은 정상 때보다 늘 수 있다
   (Redisson의 기본 재시도 3회 x 1.5초가 접수 경로의 Redis 호출마다 붙는다). 그 값을 그대로 기록한다.

4. 복구를 기다린다 (`available`로 돌아올 때까지, 보통 몇 분).

   ```bash
   until [ "$(aws elasticache describe-cache-clusters --region $REGION --cache-cluster-id $NODE \
     --query 'CacheClusters[0].CacheClusterStatus' --output text)" = available ]; do sleep 10; done; echo available
   ```

5. 캐시 재구성을 확인한다. 재부팅으로 슬롯 캐시가 비었으므로, 앱의 `SlotCacheRebuilder`(30초마다)가 DB의 점유 슬롯으로
   다시 채울 때까지는 이미 확정된 슬롯에 신청해도 조기 거절(409)이 아니라 202가 나온다. 1~2분 뒤 같은 요청이 409가 되면 복구된 것이다
   (설계 목표: 복구 후 60초 안).

   ```bash
   # 3단계에서 확정된 방 LTredisdown1-01, 시각은 3단계 로그의 startsAt
   curl -s -o /dev/null -w '%{http_code}\n' -X POST $BASE/reservations \
     -H 'Authorization: Bearer user:910000001' -H 'Idempotency-Key: probe-1' -H 'Content-Type: application/json' \
     -d '{"roomId":"LTredisdown1-01","startsAt":"<startsAt>","companions":[{"studentId":"910000002"}]}'
   # 복구 직후 202, 재구성 뒤(다른 Idempotency-Key와 다른 학번으로 다시) 409
   ```

## 관찰 방법 (증거 모으기)

| 무엇을 | 어디서 | 볼 것 |
| --- | --- | --- |
| 접수가 계속됐나 | 배경 smoke 출력, 피크 요약 | `server_errors` 0, 202 비율 100% |
| 장애 시각 | `aws elasticache describe-events --region $REGION --source-type cache-cluster --duration 60` | 재부팅 시작·완료 이벤트 |
| Redis에 연결이 끊겼나 | CloudWatch > ElastiCache > `CurrConnections` | 0으로 떨어졌다가 복구 |
| 앱이 장애를 겪었나 | `aws logs tail /ecs/studyroom --follow` | Redisson의 연결 실패 경고(`RedisConnectionException`, `Unable to connect`) |
| 이중 예약 | 피크 요약의 슬롯별 확정, `server_double_booked` | 전부 1 이하 |
| 접수 큐 정체 | CloudWatch > SQS > `ApproximateNumberOfMessagesVisible` (admission) | 장애 뒤 0으로 수렴 |
| DLQ로 샌 것 | 두 DLQ의 `ApproximateNumberOfMessagesVisible` | 0 |

알려진 한계: `ReservationIntake.degradedCount()`(캐시 장애로 조기 거절을 건너뛴 횟수)를 밖으로 내보내는 곳이 없다
(엔드포인트도 로그도 없음). 그래서 "degraded 건수"는 위의 간접 증거(Redisson 경고 로그, CurrConnections)로 보인다.
발표에서 숫자로 보여 주려면 이 값을 로그로 찍거나 지표로 내보내는 코드를 추가해야 한다(코어를 건드리는 변경이라 이번에는 하지 않았다).

## 결과 기록

| 항목 | 목표 | 측정 |
| --- | --- | --- |
| 5xx | 0 | |
| 확정 / 거절 | 40 / 960 | |
| 이중 예약 | 0 | |
| 유실 | 0 | |
| 접수 응답 p95 (장애 중, 참고) | - | |
| 최종 결과 p95 (장애 중, 참고) | - | |
| 복구 후 캐시 재구성까지 | 60초 이내 | |
