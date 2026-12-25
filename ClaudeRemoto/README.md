# ClaudeRemoto

App Android para manejar desde el móvil un Claude Code que **ya está abierto** en una consola de Windows. No usa la app de Claude. Funciona con wifi y con datos móviles, sin VPN ni abrir puertos en el router.

- `pc/`: programa de Windows (Go). Se une a la consola de Claude Code, lee su pantalla y le envía teclas.
- `android/`: la app (Java).

## Uso

1. Con Claude Code abierto en el PC, ejecuta `ClaudeRemoto.exe` y deja su ventana abierta. Si el Firewall pregunta, permite las redes privadas.
2. Instala `ClaudeRemoto.apk` en el móvil.
3. En la app, escanea el QR (o escribe el código). Solo hace falta la primera vez.

La primera vez, el programa descarga `cloudflared` (el túnel de Cloudflare) de su página oficial en GitHub y comprueba su huella antes de usarlo.

## Cómo llega el móvil al PC

La app prueba a la vez dos caminos y usa el primero que responda:

- **Red local:** directamente, por TLS.
- **Internet:** el PC abre una conexión de salida a un túnel rápido de Cloudflare, que no necesita cuenta. Su dirección cambia en cada arranque, así que el PC la deja cifrada en un buzón de [ntfy.sh](https://ntfy.sh) cuyo nombre sale del código.

Son servicios gratuitos de terceros, sin garantía de disponibilidad.

Opciones: `-solo-wifi` desactiva el acceso por internet; `-puerto 9000` cambia el puerto local; `-nuevo-codigo` invalida el código anterior (por ejemplo, si pierdes el móvil).

## Seguridad

Quien tenga el código puede manejar Claude Code en el PC. En la red local, la conexión usa TLS; el código contiene la huella del certificado del PC, que la app comprueba, y una clave aleatoria de 80 bits. Por internet, además, cada mensaje va cifrado con AES-256-GCM y claves derivadas de ese código: Cloudflare y ntfy no pueden leerlo ni repetirlo. El túnel se cierra al cerrar el programa. El programa solo escribe en procesos de Claude Code y deja de hacerlo cuando terminan.

## Límites

- Windows Terminal solo expone la pantalla visible; para ver lo anterior usa RePág/AvPág si tu versión de Claude lo admite. La consola clásica muestra hasta 400 líneas.
- Si Claude se abrió como administrador, abre ClaudeRemoto también como administrador.
- No detecta Claude Code dentro de WSL.
- No avisa con notificaciones; la app se actualiza mientras está abierta.

## Compilar

    cd pc && GOOS=windows GOARCH=amd64 go build -o ClaudeRemoto.exe .
    cd android && gradle :app:assembleRelease

La APK se firma si defines `CLAUDEREMOTO_KEYSTORE` y `CLAUDEREMOTO_KEYSTORE_PASS` (alias `clauderemoto`).
