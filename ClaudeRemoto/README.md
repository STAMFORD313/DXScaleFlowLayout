# ClaudeRemoto

App Android para manejar desde el móvil un Claude Code que **ya está abierto** en una consola de Windows. No usa la app de Claude ni ningún servidor intermedio: el móvil habla directamente con el PC.

- `pc/`: programa de Windows (Go). Se une a la consola de Claude Code, lee su pantalla y le envía teclas.
- `android/`: la app (Java).

## Uso

1. Con Claude Code abierto en el PC, ejecuta `ClaudeRemoto.exe` y deja su ventana abierta. Si el Firewall pregunta, permite las redes privadas.
2. Instala `ClaudeRemoto.apk` en el móvil, conectado a la misma red.
3. En la app, escanea el QR (o escribe la dirección y el código). Solo hace falta la primera vez.

Fuera de casa: instala una VPN como Tailscale en ambos y abre ClaudeRemoto con ella activa. No abras el puerto en el router.

Opciones: `-puerto 9000` cambia el puerto; `-nuevo-codigo` invalida el código anterior (por ejemplo, si pierdes el móvil).

## Seguridad

Quien tenga el código puede manejar Claude Code en el PC. La conexión usa TLS; el código contiene la huella del certificado del PC, que la app comprueba, y una clave aleatoria de 80 bits. El programa solo escribe en procesos de Claude Code y deja de hacerlo cuando terminan.

## Límites

- Windows Terminal solo expone la pantalla visible; para ver lo anterior usa RePág/AvPág si tu versión de Claude lo admite. La consola clásica muestra hasta 400 líneas.
- Si Claude se abrió como administrador, abre ClaudeRemoto también como administrador.
- No detecta Claude Code dentro de WSL.
- No avisa con notificaciones; la app se actualiza mientras está abierta.

## Compilar

    cd pc && GOOS=windows GOARCH=amd64 go build -o ClaudeRemoto.exe .
    cd android && gradle :app:assembleRelease

La APK se firma si defines `CLAUDEREMOTO_KEYSTORE` y `CLAUDEREMOTO_KEYSTORE_PASS` (alias `clauderemoto`).
