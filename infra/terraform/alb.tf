# 앱에는 actuator가 없다(app/build.gradle에 spring-boot-starter-actuator 없음).
# 그래서 인증 없이 부를 수 있는 가장 싼 GET인 /policy 를 쓴다. 토큰이 없으면 401이 오는데,
# 그것은 "Spring이 요청을 받아 응답했다"는 뜻이므로 200~499를 건강으로 본다.
# Redis·DB·SQS 상태는 보지 않는다. QAS-5에서 Redis를 내려도 작업이 교체되지 않게 하려는 의도다.

resource "aws_lb" "app" {
  name               = "${var.name_prefix}-alb"
  load_balancer_type = "application"
  internal           = false
  security_groups    = [aws_security_group.alb.id]
  subnets            = local.subnet_ids

  enable_deletion_protection = false
}

resource "aws_lb_target_group" "app" {
  name                 = "${var.name_prefix}-tg"
  port                 = 8080
  protocol             = "HTTP"
  target_type          = "ip"
  vpc_id               = data.aws_vpc.default.id
  deregistration_delay = 15

  health_check {
    path                = "/policy"
    matcher             = "200-499"
    interval            = 15
    timeout             = 5
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }
}

resource "aws_lb_listener" "http" {
  load_balancer_arn = aws_lb.app.arn
  port              = 80
  protocol          = "HTTP"

  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.app.arn
  }
}
