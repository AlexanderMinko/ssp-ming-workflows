# The workflows toolbox: one fat jar with every workflow's steps (java -jar /app/toolbox.jar <workflow> <step>).
# Built for linux/amd64 (the nodes are t3.large). CI pushes it to ECR eks-dev/workflows-toolbox.

# The build stage runs on the builder's own platform: a jar is the same on every platform, and Maven under amd64
# emulation on an arm64 laptop fails to unpack itself ("tar: Cannot open: Function not implemented"). On CI's amd64
# runner both platforms are the same. Only the runtime stage below is linux/amd64.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk AS build
WORKDIR /build
# Poms and the wrapper first: the dependency layer is cached until a pom changes.
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY toolbox-common/pom.xml toolbox-common/
COPY load-run/pom.xml load-run/
COPY toolbox-app/pom.xml toolbox-app/
# The sibling modules aren't built yet, so go-offline skips them instead of looking for them in Maven Central.
RUN ./mvnw -q dependency:go-offline -DexcludeGroupIds=com.ming.workflows
COPY toolbox-common/src toolbox-common/src
COPY load-run/src load-run/src
COPY toolbox-app/src toolbox-app/src
# Tests run here: a red test stops the image.
RUN ./mvnw -q package

FROM eclipse-temurin:25-jre-alpine
RUN addgroup -S -g 1001 app && adduser -S -u 1001 -G app app
USER 1001
WORKDIR /app
COPY --from=build /build/toolbox-app/target/toolbox.jar /app/toolbox.jar
# A one-threaded, short-lived CLI: SerialGC has the smallest footprint. Half of the step's 384Mi limit for heap leaves
# the rest for metaspace, thread stacks and the AWS SDK. Only the java launcher reads JDK_JAVA_OPTIONS.
ENV JDK_JAVA_OPTIONS="-XX:+UseSerialGC -XX:MaxRAMPercentage=50"
# Convenience for `docker run`. Each step in workflow.yaml still names its command: Argo's controller can't read the
# entrypoint from ECR.
ENTRYPOINT ["java", "-jar", "/app/toolbox.jar"]
