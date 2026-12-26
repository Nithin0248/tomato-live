FROM eclipse-temurin:17-jdk AS build
WORKDIR /app
COPY . .
RUN java Build.java compile

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/out/main ./classes
COPY --from=build /app/lib/*.jar ./lib/
USER 1000
EXPOSE 8080
CMD ["java", "-XX:MaxRAMPercentage=70", "-cp", "classes:lib/*", "tomato.App"]
