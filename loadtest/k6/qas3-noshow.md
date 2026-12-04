# QAS-3 (가용성): 노쇼 지연 메시지가 AWS에서 동작하나

흐름: 예약 확정 → outbox → `EventBridgeDelayedMessageScheduler`가 예약별 1회성 일정 `at(...)`을 만든다 → 시각이 되면
Scheduler가 timer 큐(SQS)에 메시지를 넣는다 → `TimerQueueListener`가 `NoShowTimeoutHandler`를 부른다 →
조건부 UPDATE로 `CANCELED(reason=NO_SHOW)`가 되고 슬롯이 풀린다. 목표는 유예 만료 뒤 약 60초 안에 풀리는 것이다
(`at()`이 분 단위라서 최대 약 1분 늦는다).

앱은 일정을 전용 그룹(`terraform output scheduler_group`, 기본 `studyroom`)에 만든다. 일정 이름은 `noshow_<예약 id>`다
(키 `noshow:<id>`의 `:`가 `_`로 바뀐다).

## 준비

노쇼 판정은 슬롯 시작 + 유예(기본 10분)이고, 내일 슬롯이면 내일까지 기다려야 한다. 그래서 두 가지를 쓴다.

- 이미 시작한 슬롯을 신청한다. 늦게 잡은 예약의 입실 마감은 신청 시각 + 유예다(운영 시간 안, 슬롯 끝 20분 전까지 신청 가능).
  KST 9~21시 사이에, 정시 기준 40분 안에 시작한다.
- 유예를 줄인다: `terraform apply -var grace_minutes=2` (작업이 새로 배포된다). 기다리는 시간이 5분 안팎이 된다.

```bash
cd infra/terraform
BASE=$(terraform output -raw alb_url); REGION=$(terraform output -raw region); GROUP=$(terraform output -raw scheduler_group)
# KST는 UTC+9 정시 오프셋이라 UTC 정시가 곧 지금 KST 슬롯의 시작이다
START=$(date -u +%Y-%m-%dT%H:00:00Z); echo $START
```

## 절차

1. 두 건을 예약한다. 하나(NS-1)는 입실하지 않고, 하나(NS-2)는 입실해서 대조군으로 쓴다. 최소 인원 2명이라 동행이 필요하다.

   ```bash
   for n in 1 2; do
     curl -s -X POST $BASE/reservations -H "Authorization: Bearer user:92000000$n" -H "Idempotency-Key: ns-$(date +%s)-$n" \
       -H 'Content-Type: application/json' \
       -d "{\"roomId\":\"NS-$n\",\"startsAt\":\"$START\",\"companions\":[{\"studentId\":\"93000000$n\"}]}"; echo
   done
   # 응답의 ticketId(R-...)를 ID1, ID2로 적어 둔다
   curl -s $BASE/tickets/$ID1 -H 'Authorization: Bearer user:920000001'      # CONFIRMED가 될 때까지
   ```

2. 일정이 보이는지 확인한다 (EventBridge 일정 생성).

   ```bash
   aws scheduler list-schedules --region $REGION --group-name $GROUP --name-prefix noshow_ \
     --query 'Schedules[].Name' --output text
   aws scheduler get-schedule --region $REGION --group-name $GROUP --name noshow_$ID1 \
     --query '{expr:ScheduleExpression,target:Target.Arn,after:ActionAfterCompletion}'
   ```

   `at(YYYY-MM-DDTHH:MM:SS)`가 입실 마감 시각이고, 대상은 timer 큐, `after`는 DELETE여야 한다.
   마감 시각은 `GET /reservations/$ID1` 의 `checkInDeadline`과 같다.

3. 대조군 NS-2는 입실한다. 입실하면 일정이 지워져야 한다.

   ```bash
   curl -s -X POST $BASE/devices/qr/scan -H 'Content-Type: application/json' \
     -d "{\"payload\":\"RSV:$ID2\",\"roomId\":\"NS-2\"}"            # {"checkedIn":true,...}
   aws scheduler list-schedules --region $REGION --group-name $GROUP --name-prefix noshow_ --query 'Schedules[].Name' --output text
   # noshow_$ID2 는 사라지고 noshow_$ID1 만 남아야 한다 (입실 시 delayed.cancel)
   ```

4. 마감 시각 + 1~2분을 기다린 뒤 NS-1이 풀렸는지 본다.

   ```bash
   curl -s $BASE/reservations/$ID1 -H 'Authorization: Bearer user:920000001'
   # status=CANCELED, reason=NO_SHOW, updatedAt - checkInDeadline 이 해제 지연이다 (목표 60초 안)
   curl -s "$BASE/slots?roomId=NS-1,NS-2&from=$START&to=$(date -u -v+2H +%Y-%m-%dT%H:00:00Z 2>/dev/null || date -u -d '+2 hour' +%Y-%m-%dT%H:00:00Z)" \
     -H 'Authorization: Bearer user:920000001'
   # NS-1은 빠지고 NS-2(입실)만 남는다
   curl -s $BASE/reservations/$ID2 -H 'Authorization: Bearer user:920000002'   # CHECKED_IN 그대로
   ```

5. 정리 증거를 본다.

   - 일정이 끝나고 자동으로 지워졌다: `aws scheduler list-schedules ...` 결과가 비어 있다 (`ActionAfterCompletion=DELETE`).
   - timer 큐를 거쳐 처리됐다: CloudWatch > SQS > timer 큐의 `NumberOfMessagesSent`와 `NumberOfMessagesDeleted`가 1씩 늘었다.
   - DLQ가 비어 있다: timer DLQ의 `ApproximateNumberOfMessagesVisible`이 0.
   - 앱이 해제했다: `aws logs tail /ecs/studyroom --since 15m` (앱은 정상 처리를 로그로 남기지 않는다. 위 4번의 DB 상태가 증거다).

## 중복 전달 시험 (선택)

표준 큐는 같은 메시지를 두 번 줄 수 있다. 앱은 조건부 UPDATE로 한 번만 반영한다(`updateStatusIf(... CONFIRMED -> CANCELED)`).
이미 해제된 예약의 메시지를 수동으로 다시 넣어도 상태가 변하지 않는 것을 보인다.

```bash
aws sqs send-message --region $REGION --queue-url $(terraform output -raw timer_queue_url) \
  --message-body '<EventBridge 일정의 Input과 같은 JSON. get-schedule의 Target.Input 값을 그대로 쓴다>'
curl -s $BASE/reservations/$ID1 -H 'Authorization: Bearer user:920000001'      # 여전히 CANCELED, updatedAt 그대로
```

일정이 이미 지워져 `Target.Input`을 못 볼 때를 대비해, 2단계에서 `get-schedule --query Target.Input`을 미리 저장해 둔다.

## 결과 기록

| 항목 | 목표 | 측정 |
| --- | --- | --- |
| 일정 생성 확인 (그룹·이름·at 시각) | 보임 | |
| 입실 건의 일정 | 삭제됨 | |
| 노쇼 해제 지연 (checkInDeadline -> updatedAt) | 60초 이내 | |
| 해제된 슬롯 | /slots에서 사라짐 | |
| 중복 메시지 | 상태 불변 | |
| timer DLQ | 0건 | |
