# Build from the repository root: docker build -f deploy/web.Dockerfile .

FROM node:22-alpine AS ui
WORKDIR /ui
COPY ui/package.json ui/package-lock.json ./
RUN npm ci
COPY ui/ ./
RUN npm run build

FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
COPY --from=ui /ui/dist ui/dist
# The UI was built in the stage above; copy it in instead of running npm here.
RUN ./gradlew :web:bootJar -PskipUi --no-daemon


FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/web/build/libs/web-*.jar app.jar
EXPOSE 8080
# The scanner's address changes with each of its deploys, so names are looked up again after 5 s.
ENTRYPOINT ["java", "-Dsun.net.inetaddr.ttl=5", "-jar", "/app/app.jar"]
