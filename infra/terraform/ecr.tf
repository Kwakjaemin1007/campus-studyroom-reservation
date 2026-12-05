resource "aws_ecr_repository" "app" {
  name                 = "${var.name_prefix}-app"
  image_tag_mutability = "MUTABLE"
  force_delete         = true # 이미지가 남아 있어도 terraform destroy가 지운다
}
