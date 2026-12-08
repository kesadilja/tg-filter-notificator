#!/bin/sh
set -eu

exec docker compose exec app java \
    -Dloader.main=io.github.telegram.TelegramAuthCli \
    -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher "$@"
