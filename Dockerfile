FROM eclipse-temurin:21-jre

LABEL com.yeogido.backend.scheduler=mysql-shedlock

WORKDIR /app

COPY build/libs/*.jar app.jar

EXPOSE 8080

ENTRYPOINT ["java", "-Duser.timezone=Asia/Seoul", "-jar", "app.jar"]
