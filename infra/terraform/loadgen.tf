# 선택: 같은 리전의 k6 부하 발생기. enable_loadgen=true 일 때만 만든다.
# 접속은 SSM Session Manager로만 한다(SSH 키·인바운드 포트 없음).
# k6 스크립트는 user_data로 /opt/loadtest 에 깔린다.

data "aws_ssm_parameter" "al2023" {
  count = var.enable_loadgen ? 1 : 0
  name  = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64" # t3 계열(x86_64). Fargate의 cpu_architecture와 무관
}

resource "aws_security_group" "loadgen" {
  count       = var.enable_loadgen ? 1 : 0
  name        = "${var.name_prefix}-loadgen"
  description = "k6 load generator: no inbound"
  vpc_id      = data.aws_vpc.default.id
}

resource "aws_vpc_security_group_egress_rule" "loadgen_all" {
  count             = var.enable_loadgen ? 1 : 0
  security_group_id = aws_security_group.loadgen[0].id
  ip_protocol       = "-1"
  cidr_ipv4         = "0.0.0.0/0"
}

data "aws_iam_policy_document" "ec2_trust" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["ec2.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "loadgen" {
  count              = var.enable_loadgen ? 1 : 0
  name               = "${var.name_prefix}-loadgen"
  assume_role_policy = data.aws_iam_policy_document.ec2_trust.json
}

resource "aws_iam_role_policy_attachment" "loadgen_ssm" {
  count      = var.enable_loadgen ? 1 : 0
  role       = aws_iam_role.loadgen[0].name
  policy_arn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

resource "aws_iam_instance_profile" "loadgen" {
  count = var.enable_loadgen ? 1 : 0
  name  = "${var.name_prefix}-loadgen"
  role  = aws_iam_role.loadgen[0].name
}

resource "aws_instance" "loadgen" {
  count                       = var.enable_loadgen ? 1 : 0
  ami                         = data.aws_ssm_parameter.al2023[0].value
  instance_type               = var.loadgen_instance_type
  subnet_id                   = local.subnet_ids[0]
  vpc_security_group_ids      = [aws_security_group.loadgen[0].id]
  iam_instance_profile        = aws_iam_instance_profile.loadgen[0].name
  associate_public_ip_address = true

  user_data_base64 = base64gzip(templatefile("${path.module}/loadgen-cloud-init.yaml.tftpl", {
    qas1_js  = base64gzip(file("${path.module}/../../loadtest/k6/qas1-peak.js"))
    smoke_js = base64gzip(file("${path.module}/../../loadtest/k6/smoke.js"))
  }))

  tags = {
    Name = "${var.name_prefix}-loadgen"
  }
}

# 같은 VPC 안에서 ALB의 공인 DNS 주소로 접속하면 출발지가 인스턴스의 공인 IP로 보일 수 있다.
# 보안 그룹 참조와 공인 IP /32를 둘 다 열어 둔다.
resource "aws_vpc_security_group_ingress_rule" "alb_http_from_loadgen_sg" {
  count                        = var.enable_loadgen ? 1 : 0
  security_group_id            = aws_security_group.alb.id
  description                  = "k6 load generator (sg)"
  ip_protocol                  = "tcp"
  from_port                    = 80
  to_port                      = 80
  referenced_security_group_id = aws_security_group.loadgen[0].id
}

resource "aws_vpc_security_group_ingress_rule" "alb_http_from_loadgen_ip" {
  count             = var.enable_loadgen ? 1 : 0
  security_group_id = aws_security_group.alb.id
  description       = "k6 load generator (public ip)"
  ip_protocol       = "tcp"
  from_port         = 80
  to_port           = 80
  cidr_ipv4         = "${aws_instance.loadgen[0].public_ip}/32"
}
