data "aws_iam_policy_document" "ecs_tasks_trust" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }
  }
}

# ---- 실행 역할: 이미지 가져오기, 로그 쓰기, DB 비밀번호 읽기 ----

resource "aws_iam_role" "execution" {
  name               = "${var.name_prefix}-ecs-execution"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_trust.json
}

resource "aws_iam_role_policy_attachment" "execution_managed" {
  role       = aws_iam_role.execution.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}

data "aws_iam_policy_document" "execution_ssm" {
  statement {
    actions   = ["ssm:GetParameters"]
    resources = [aws_ssm_parameter.db_password.arn]
  }
}

resource "aws_iam_role_policy" "execution_ssm" {
  name   = "read-db-password"
  role   = aws_iam_role.execution.id
  policy = data.aws_iam_policy_document.execution_ssm.json
}

# ---- 작업 역할: 앱이 AWS를 부를 때 쓰는 권한(최소 권한) ----

resource "aws_iam_role" "task" {
  name               = "${var.name_prefix}-ecs-task"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_trust.json
}

data "aws_iam_policy_document" "task" {
  # 접수 큐·timer 큐에 넣기 (SqsAdmissionQueue.enqueue, EventBridgeDelayedMessageScheduler의 이미 지난 시각 즉시 발송)
  statement {
    sid       = "SqsSend"
    actions   = ["sqs:SendMessage"]
    resources = [aws_sqs_queue.admission.arn, aws_sqs_queue.timer.arn]
  }

  # 네 큐 모두 읽고 지우고 가시성 조정 (워커, TimerQueueListener, DLQ 리스너, depth()의 GetQueueAttributes)
  statement {
    sid = "SqsConsume"
    actions = [
      "sqs:ReceiveMessage",
      "sqs:DeleteMessage",
      "sqs:ChangeMessageVisibility",
      "sqs:GetQueueAttributes",
    ]
    resources = [
      aws_sqs_queue.admission.arn,
      aws_sqs_queue.admission_dlq.arn,
      aws_sqs_queue.timer.arn,
      aws_sqs_queue.timer_dlq.arn,
    ]
  }

  # 예약별 1회성 일정 만들기·지우기 (전용 그룹의 일정만)
  statement {
    sid     = "SchedulerManage"
    actions = ["scheduler:CreateSchedule", "scheduler:DeleteSchedule", "scheduler:GetSchedule"]
    resources = [
      "arn:aws:scheduler:${var.region}:${local.account_id}:schedule/${aws_scheduler_schedule_group.app.name}/*",
    ]
  }

  # 일정에 붙일 역할을 Scheduler에게만 넘길 수 있다
  statement {
    sid       = "PassSchedulerRole"
    actions   = ["iam:PassRole"]
    resources = [aws_iam_role.scheduler.arn]

    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["scheduler.amazonaws.com"]
    }
  }

  # aws ecs execute-command 로 컨테이너에 들어가 볼 때 필요하다
  statement {
    sid = "EcsExec"
    actions = [
      "ssmmessages:CreateControlChannel",
      "ssmmessages:CreateDataChannel",
      "ssmmessages:OpenControlChannel",
      "ssmmessages:OpenDataChannel",
    ]
    resources = ["*"]
  }
}

resource "aws_iam_role_policy" "task" {
  name   = "studyroom-app"
  role   = aws_iam_role.task.id
  policy = data.aws_iam_policy_document.task.json
}
