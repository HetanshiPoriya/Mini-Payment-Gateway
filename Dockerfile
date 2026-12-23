# One file for every service. The build stage is shared, so the code is compiled once:
#   docker build --build-arg MODULE=payments-service .
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -T 4 package -DskipTests

FROM eclipse-temurin:21-jre-alpine
ARG MODULE
RUN adduser -D -H app
USER app
COPY --from=build /src/${MODULE}/target/${MODULE}.jar /app.jar
ENTRYPOINT ["java", "-jar", "/app.jar"]
