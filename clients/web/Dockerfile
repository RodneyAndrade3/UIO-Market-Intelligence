FROM node:22.22.2-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY index.html ./
COPY src ./src
RUN npm run build

FROM nginx:1.28.2-alpine
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
