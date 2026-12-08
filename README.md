# Thebestduke

Este repositorio contiene dos proyectos:

| Carpeta | Qué hace |
|---|---|
| [`puente-tv/`](puente-tv/README.md) | **Control del televisor Samsung desde el iPhone.** Programa para el PC con Windows que hace de puente entre el iPhone y el televisor. |
| raíz (`app/`) | App Android para controlar un celular Samsung desde otro celular (descrita abajo). |

---

# Control Remoto

App Android para controlar un celular Samsung (o cualquier Android 8+) desde otro celular, en la misma red Wi-Fi.

- **Celular controlado (Samsung):** se instala la app. Comparte su pantalla y ejecuta los toques.
- **Celular controlador:** no instala nada. Abre una dirección en el navegador (Chrome, Samsung Internet, Safari).

## Qué permite hacer desde el controlador

- Ver la pantalla en vivo como video H.264 codificado por el hardware del Samsung, hasta 60 fps.
- Elegir la calidad desde el controlador (botón *Más*):
  | Nivel | Resolución (lado largo) | Fotogramas | Tasa de datos |
  |---|---|---|---|
  | Fluida | hasta 1280 px | hasta 60 fps | 4 Mbps |
  | Equilibrada (predeterminada) | hasta 1920 px | hasta 60 fps | 8 Mbps |
  | Máxima | resolución nativa, hasta 2560 px | hasta 60 fps | 16 Mbps |
- Si el navegador del controlador no reproduce video en vivo, la app pasa sola al modo de imágenes JPEG.
- Tocar, mantener presionado y deslizar sobre la imagen.
- Botones Atrás, Inicio y Recientes.
- Notificaciones, Ajustes rápidos, Volumen + / −, Encender pantalla, Bloquear, Captura de pantalla, Menú de apagado.
- Escribir texto en el campo seleccionado, borrar y Enter.

## Instalación en el Samsung

1. Descarga `ControlRemoto.apk` (Releases de este repositorio, etiqueta `ultima-version`).
2. Ábrelo y permite *Instalar aplicaciones desconocidas* para el navegador o Mis Archivos.
3. Abre **Control Remoto** y sigue los pasos en pantalla:
   - **Paso 1 – Accesibilidad:** Ajustes › Accesibilidad › Aplicaciones instaladas › Control Remoto › Activar.
     En Android 13 o superior, si el interruptor aparece bloqueado: Ajustes › Aplicaciones › Control Remoto › menú ⋮ › **Permitir ajustes restringidos**, y vuelve a activarlo.
   - **Paso 2 – Iniciar servidor:** acepta compartir la pantalla (Pantalla completa).
   - **Paso 3:** la app muestra la dirección (por ejemplo `http://192.168.1.25:8080`) y un PIN de 6 dígitos.
4. Recomendado: Ajustes › Aplicaciones › Control Remoto › Batería › **Sin restricciones**.

## Uso desde el otro celular

1. Conéctalo a la misma red Wi-Fi que el Samsung. Si no hay Wi-Fi, activa el punto de acceso del Samsung y conecta el otro celular a él.
2. Abre en el navegador la dirección que muestra la app y escribe el PIN.

## Cómo se logra la fluidez

- La pantalla se comprime en el chip de video del Samsung (MediaCodec), sin copias por el procesador.
- El controlador recibe solo los cambios entre fotogramas; si la pantalla está quieta casi no se envían datos.
- El reproductor se mantiene pegado al último fotograma recibido (retraso de reproducción medido en pruebas: 45 a 75 ms, sin contar la red).
- Si la red se satura, se descartan fotogramas y se pide uno completo nuevo, en lugar de acumular retraso.
- Sin controladores conectados no se captura nada, para ahorrar batería.
- El indicador superior del controlador muestra el modo y los fps reales.

## Seguridad

- Sin el PIN no se recibe imagen ni se acepta ninguna orden. Tras 5 intentos fallidos se bloquea el acceso 60 segundos.
- El PIN cambia cada vez que se inicia el servidor.
- La conexión es local y sin cifrar (HTTP): úsala solo en redes de confianza (tu casa o tu propio punto de acceso), no en Wi-Fi públicas.
- El servidor se detiene desde la app, desde la notificación (botón *Detener*) o desde el indicador de pantalla compartida de Android.

## Limitaciones conocidas

- Funciona solo dentro de la misma red local; no por internet.
- Si en tu modelo la pantalla de bloqueo no responde a los toques remotos, desbloquea el Samsung a mano antes de empezar.
- Las apps que protegen su pantalla contra capturas (por ejemplo, apps bancarias o de video) se ven en negro, por restricción del sistema.

## Compilar

Requiere JDK 17 y Android SDK 35.

```bash
./gradlew testDebugUnitTest assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Cada `push` compila en GitHub Actions y publica el APK en Releases (`ultima-version`).
La llave `app/debug.keystore` es una llave de depuración (contraseña pública `android`) incluida para que todas las compilaciones tengan la misma firma y la app se pueda actualizar sin desinstalarla. No es apta para publicar en Play Store.
