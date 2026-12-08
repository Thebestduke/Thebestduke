# Puente TV

Control remoto para un televisor Samsung (modelos 2018 en adelante, sistema Tizen) que se usa desde el iPhone.
El PC con Windows hace de puente: el iPhone abre una página que sirve el PC, y el PC envía las órdenes al televisor por la red local.

```
iPhone (Safari)  ──Wi-Fi──>  PC con Windows (PuenteTV.exe)  ──red local──>  Televisor Samsung
```

El puente es necesario porque el televisor exige una conexión cifrada con un certificado propio que Safari en el iPhone no acepta.

## Instalación en el PC

1. Descarga `PuenteTV.exe` desde Releases (etiqueta `puente-tv`).
2. Ábrelo. Si Windows muestra el aviso de SmartScreen, elige *Más información* y luego *Ejecutar de todas formas* (el programa no está firmado).
3. Si el Firewall de Windows pregunta, permite el acceso en **redes privadas**. Sin ese permiso el iPhone no puede conectarse.
4. Se abre el navegador con la página de configuración (`http://localhost:8080/pc`):
   - Pulsa **Buscar televisores** y elige el tuyo, o escribe su dirección IP.
   - En el televisor aparece un aviso para permitir el acceso: elige **Permitir**. Esto se hace una sola vez; el permiso queda guardado.
5. Marca **Iniciar con Windows** si quieres que el puente esté siempre activo.

## Uso desde el iPhone

1. Conecta el iPhone a la misma red Wi-Fi que el PC.
2. Escanea con la Cámara el código QR de la página de configuración y abre el enlace.
3. En Safari toca *Compartir* › *Agregar a inicio*. Queda como una app más.

## Funciones

- Encender y apagar. El encendido funciona por red (Wake-on-LAN); en el televisor debe estar activada la opción de encendido con dispositivo móvil (su nombre y ubicación cambian según el año del modelo; suele estar en Ajustes › General › Red › Configuración experta).
- Cruceta, OK, Atrás, Inicio, Menú, Fuente, Info, Silencio.
- Volumen y canales; mantener presionado repite la tecla.
- Retroceder, avanzar, reproducir y pausar.
- Abrir aplicaciones instaladas en el televisor.
- Escribir texto en los buscadores del televisor desde el teclado del iPhone.
- Teclado numérico, Guía y Canal previo.

## Datos y privacidad

- Todo ocurre dentro de la red de la casa; el programa no se conecta a internet.
- La configuración (IP del televisor, permiso y dirección MAC) se guarda en `%APPDATA%\PuenteTV\config.json`, y el registro en `%APPDATA%\PuenteTV\registro.txt`.
- Las funciones de administración (inicio con Windows y detener el puente) solo responden desde el propio PC.

## Problemas frecuentes

| Síntoma | Qué revisar |
|---|---|
| El iPhone no abre la página | Que esté en el mismo Wi-Fi que el PC y que el Firewall permita Puente TV en redes privadas. |
| No encuentra el televisor | Que el televisor esté encendido y en la misma red; escribe la IP a mano (Ajustes › General › Red › Estado de red). |
| Dice que el acceso fue rechazado | En el televisor: Ajustes › General › Administrador de dispositivos externos › Administrador de conexión de dispositivos › Lista de dispositivos; borra *Control Remoto iPhone* y vuelve a elegir el televisor. Los nombres de los menús varían según el año. |
| No enciende | Activa el encendido con dispositivo móvil en el televisor. Si el televisor está conectado por Wi-Fi, algunos modelos solo despiertan si estuvieron encendidos recientemente. |

## Compilar

Requiere Go 1.24 o superior.

```
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-H windowsgui -s -w" -o PuenteTV.exe .
```

El flujo `.github/workflows/puente-tv.yml` compila y publica el ejecutable en cada cambio de esta carpeta.

## Créditos

Íconos: [Solar Linear](https://github.com/480-Design/Solar-Icon-Set) de 480 Design, licencia CC BY 4.0.
