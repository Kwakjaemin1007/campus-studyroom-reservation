# 접수 큐(FIFO 고처리량) + DLQ, 지연 메시지 큐(표준) + DLQ, EventBridge Scheduler 그룹과 역할.
# maxReceiveCount는 코어 SystemConfig.defaults()의 3과 같다. 앱에서 바꾸려면 studyroom.max-receive-count를 같은 값으로 맞춘다.

locals {
  max_receive_count = 3
}

# ---- 접수 큐 ----

resource "aws_sqs_queue" "admission_dlq" {
  name                        = "${var.name_prefix}-admission-dlq.fifo"
  fifo_queue                  = true
  content_based_deduplication = false
  deduplication_scope         = "messageGroup"
  fifo_throughput_limit       = "perMessageGroupId"
  message_retention_seconds   = 1209600
}

resource "aws_sqs_queue" "admission" {
  name                        = "${var.name_prefix}-admission.fifo"
  fifo_queue                  = true
  content_based_deduplication = false # 앱이 MessageDeduplicationId(요청 id)를 직접 준다
  deduplication_scope         = "messageGroup"
  fifo_throughput_limit       = "perMessageGroupId"
  visibility_timeout_seconds  = 30

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.admission_dlq.arn
    maxReceiveCount     = local.max_receive_count
  })
}

# ---- 지연 메시지 큐(노쇼·마감·이용 종료) ----

resource "aws_sqs_queue" "timer_dlq" {
  name                      = "${var.name_prefix}-timer-dlq"
  message_retention_seconds = 1209600
}

resource "aws_sqs_queue" "timer" {
  name = "${var.name_prefix}-timer"
  # 앱이 한 번에 받은 10건을 스레드 몇 개로 나눠 처리한다. 느린 SLOT_CLOSE가 있어도 중복 전달되지 않게 넉넉히 둔다.
  visibility_timeout_seconds = 120

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.timer_dlq.arn
    maxReceiveCount     = local.max_receive_count
  })
}

# ---- EventBridge Scheduler ----
# 앱은 일정 그룹 이름을 studyroom.aws.scheduler-group 으로 읽는다(application.yml 기본값은 default).
# 전용 그룹을 만들어 두면 terraform destroy 때 남은 일정도 같이 지워지고, 콘솔·CLI에서 보기도 쉽다.

resource "aws_scheduler_schedule_group" "app" {
  name = var.name_prefix
}

data "aws_iam_policy_document" "scheduler_trust" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["scheduler.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }
}

resource "aws_iam_role" "scheduler" {
  name               = "${var.name_prefix}-scheduler"
  assume_role_policy = data.aws_iam_policy_document.scheduler_trust.json
}

data "aws_iam_policy_document" "scheduler_send" {
  statement {
    actions   = ["sqs:SendMessage"]
    resources = [aws_sqs_queue.timer.arn]
  }
}

resource "aws_iam_role_policy" "scheduler_send" {
  name   = "send-to-timer-queue"
  role   = aws_iam_role.scheduler.id
  policy = data.aws_iam_policy_document.scheduler_send.json
}
