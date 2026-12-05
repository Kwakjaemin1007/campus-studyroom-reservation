# app 모듈(Spring Boot) 이미지. 빌드 컨텍스트는 저장소 루트다:
#   docker buildx build --platform linux/amd64 -f app/Dockerfile -t <ECR주소>:latest --push .
#
# 맥북 M 시리즈에서도 --platform linux/amd64 로 만들면 Fargate(X86_64)에서 그대로 돈다.
# 빌드 단계를 $BUILDPLATFORM(내 컴퓨터의 CPU)에 고정했기 때문에 Gradle은 에뮬레이션 없이 빠르게 돌고,
# 최종 단계는 jar를 복사만 하므로(RUN 없음) 에뮬레이션 비용이 거의 없다.
# Fargate를 ARM64로 쓰려면 --platform linux/arm64 로 빌드하고 terraform 변수 cpu_architecture="ARM64"를 준다.

FROM --platform=$BUILDPLATFORM eclipse-temurin:17-jdk AS build
WORKDIR /src

# 의존성 내려받기 층을 캐시하려고 빌드 설정을 먼저 복사한다.
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
COPY core/build.gradle core/build.gradle
COPY app/build.gradle app/build.gradle
RUN chmod +x gradlew

COPY core/src core/src
COPY app/src app/src
# 테스트는 이미지 빌드에서 돌리지 않는다(./gradlew :core:test 는 따로 돌린다).
RUN ./gradlew --no-daemon -Dorg.gradle.jvmargs=-Xmx1g :app:bootJar -x test \
    && cp "$(ls app/build/libs/*.jar | grep -v -- '-plain.jar' | head -n 1)" /src/app.jar

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /src/app.jar /app/app.jar
# 숫자 UID는 /etc/passwd에 없어도 되므로 RUN 없이 비루트로 돈다.
USER 10001:10001
EXPOSE 8080
# 프로필(aws)과 모든 STUDYROOM_* 값은 ECS 작업 정의의 환경 변수로 들어온다.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/app.jar"]
