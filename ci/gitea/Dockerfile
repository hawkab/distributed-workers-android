FROM node:20-bookworm@sha256:8f693eaa7e0a8e71560c9a82b55fd54c2ae920a2ba5d2cde28bac7d1c01c9ba5
COPY actions/ /opt/fleet/actions/
COPY actions.sha256 /opt/fleet/
RUN cd /opt/fleet && sha256sum -c actions.sha256
COPY android/ /opt/fleet/
ENV JAVA_HOME=/opt/fleet/java ANDROID_HOME=/opt/fleet/sdk ANDROID_SDK_ROOT=/opt/fleet/sdk GRADLE_USER_HOME=/opt/fleet/gradle
ENV PATH="/opt/fleet/java/bin:/opt/fleet/sdk/build-tools/36.0.0:${PATH}"
RUN java -version && aapt2 version && apksigner version && gpg --version
COPY checkout.py qualify.py operator.gpg /opt/fleet/
COPY artifact_paths.py /opt/fleet/
RUN python3 /opt/fleet/artifact_paths.py
