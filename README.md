# AutoKuźnia (CreatorS) – Fabric 1.21.4

Sam wciska SPACJĘ (zatrzymuje wskaźnik), gdy wskaźnik jest na środku paska w minigrze Kuźnia,
z poprawką na ping, czyli trafia IDEALNIE albo DOBRZE.

## Budowanie
Potrzebujesz Javy 21. W folderze projektu uruchom:
- Windows: `gradlew.bat build`
- Linux/Mac: `./gradlew build`

Gotowy plik: `build/libs/AutoKuznia-1.0.0.jar`. Wrzuć go do `.minecraft/mods` razem z Fabric API.

## Sterowanie
- **K**: włącz/wyłącz
- `/kuznia`: status i lista komend
- `/kuznia hud`: podgląd na ekranie (pozycja wskaźnika, prędkość, ping)
- `/kuznia lead <ms>`: dodatkowe wyprzedzenie (domyślnie 25). Gdy mod klika ZA PÓŹNO, zwiększ. Gdy ZA WCZEŚNIE, zmniejsz.
- `/kuznia tol <px>`: tolerancja trafienia (domyślnie 3)
- `/kuznia offset <px>`: przesuwa cel w lewo (-) lub w prawo (+)
- `/kuznia debug`: zapisuje teksty HUD do `logs/latest.log` (do diagnozy)
