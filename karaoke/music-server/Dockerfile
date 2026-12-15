FROM node:20-alpine
RUN apk add --no-cache python3 py3-pip ffmpeg && \
    pip3 install --break-system-packages -U yt-dlp
WORKDIR /app
COPY package.json index.js ./
EXPOSE 8788
CMD ["node", "index.js"]
