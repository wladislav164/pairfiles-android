# Сборка APK в облаке (GitHub Actions)

## Исправление gradlew (важно!)
В предыдущем архиве файлы gradlew и gradlew.bat были испорчены (HTML вместо скрипта).
Здесь они настоящие. Обнови их в репозитории:
1. Add file -> Upload files -> перетащи из этой папки gradlew и gradlew.bat
   (поверх старых в репозитории) -> Commit changes.
2. .github/workflows/build.yml уже в репозитории (или создай по тексту из чата).
3. Actions -> build-apk -> Run workflow.
4. Через 3-6 минут: Artifacts -> pairfiles-apk -> внутри app-debug.apk.

## Обновления приложения
После правок: загрузи изменённые файлы -> Commit -> Actions -> Run workflow.
