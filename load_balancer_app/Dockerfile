
# docker-lb/Dockerfile
FROM pedrombmachado/ntu_lubuntu:comp20081

# Install Java once, baked into the image
RUN apt-get update && apt-get install -y default-jdk && rm -rf /var/lib/apt/lists/*

# Where your app (mounted from host) lives
WORKDIR /home/ntu-user/app

# Start command: compile then run (so your mounted sources are used)
CMD ["bash", "-lc", "cd /home/ntu-user/app && javac -cp '.:lib/*' *.java && exec java -cp '.:lib/*' MainServer"]

# Expose the service port
EXPOSE 1234
