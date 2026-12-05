<h1 align="center">Tuneup for TV</h1>

<p align="center">
  Mirá, detené, deshabilitá, restaurá y desinstalá las apps de tu propio Android TV, con el control remoto y sin computadora.
</p>

<p align="center">
  <img alt="Android TV" src="https://img.shields.io/badge/Android%20TV-8.0%2B-3DDC84?logo=androidtv&logoColor=white">
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white">
  <a href="https://github.com/icarloscornejo/TuneupForTV/releases/latest"><img alt="Release" src="https://img.shields.io/github/v/release/icarloscornejo/TuneupForTV"></a>
  <img alt="Licencia" src="https://img.shields.io/badge/licencia-Apache%202.0-lightgrey">
</p>

<p align="center">
  <a href="README.md">Read in English</a>
</p>

<p align="center">
  <img src="screenshots/home.png" alt="Inicio" width="860">
</p>

Tuneup habla con el ADB del propio TV por la red, así que solo funciona en un aparato que controlás vos. Está hecho con
Kotlin y Jetpack Compose para un control remoto con cruceta, y probado en un Sony BRAVIA BF1 y un Xiaomi MiTV.

Nació inspirada en [backgroundappslist](https://github.com/visnkmr/backgroundappslist), una pequeña app legendaria que
mostraba qué corre en segundo plano. Tuneup lleva esa idea a la pantalla grande y va más lejos: actúa sobre lo que
muestra, con seguridad y con una forma de volver atrás.

Y cuando termina la limpieza, un último paso opcional ofrece **LightLauncher**: un launcher diminuto con la calma visual
de la pantalla de inicio de Apple TV pero con aire Android. Es para quien solo quiere un TV limpio, sin temas, sin
widgets y sin ajustes interminables: solo velocidad y sencillez.

## Qué hace

<table>
  <tr>
    <td width="50%"><img src="screenshots/packages.png" alt="Paquetes"><br><b>Paquetes</b><br>Cada app con su categoría y estado. Deshabilitá, restaurá, forzá la detención y desinstalá una o varias a la vez.</td>
    <td width="50%"><img src="screenshots/packages-grid.png" alt="Paquetes en cuadrícula"><br><b>Lista o cuadrícula</b><br>Paquetes y Procesos guardan cada uno su vista, orden, visibilidad y categorías.</td>
  </tr>
  <tr>
    <td width="50%"><img src="screenshots/package-detail.png" alt="Página de un paquete"><br><b>Página del paquete</b><br>Las acciones que permite la guarda, los detalles, y por qué un paquete está protegido cuando lo está.</td>
    <td width="50%"><img src="screenshots/processes.png" alt="Procesos"><br><b>Procesos</b><br>Qué corre ahora y cuánta memoria usa. Forzá la detención de una app o de todo lo listado, y avisa cuando Android abre una otra vez.</td>
  </tr>
  <tr>
    <td width="50%"><img src="screenshots/health.png" alt="Salud"><br><b>Salud</b><br>Memoria, swap, CPU y fallos recientes, comparados con el inicio de la sesión.</td>
    <td width="50%"><img src="screenshots/packages-settings.png" alt="Ajustes de una lista"><br><b>Ajustes de cada lista</b><br>Orden, vista, y si se incluyen las apps y servicios del sistema.</td>
  </tr>
</table>

**Prueba de velocidad** mide descarga, subida, ping y jitter, y te dice para qué calidad de video alcanza la conexión.
Funciona aunque Tuneup no haya podido conectarse al ADB del TV. Al correrla se conecta con `speed.cloudflare.com` y
mueve datos de verdad, así que tenelo en cuenta si tu conexión tiene límite: en una línea rápida una corrida mueve
hasta unos 700 MB.

Debajo del resultado aparece la velocidad máxima alcanzada con cada tamaño de solicitud y, cuando Android lo dice, la
velocidad del enlace del propio TV. Un TV a menudo marca menos que tu plan por su lado de la línea: su Wi-Fi, un puerto
Ethernet de 100 Mbps o su procesador. Cloudflare limita cuánto puede pedir una dirección; si pasa a media prueba ves lo
medido, marcado como recortado, y cuánto esperar. En una línea rápida contá con una prueba completa por hora. Cuando no
se pudo medir nada útil, ofrece primero fast.com, y M-Lab cuando volvés de ahí.

Además de Cloudflare, que es el predeterminado, la prueba puede correr contra [M-Lab](https://www.measurementlab.net)
(Measurement Lab): elegilo con **Servicio**, o aceptá la oferta cuando Cloudflare falla. M-Lab publica como datos
abiertos los resultados de cada prueba, incluida tu dirección IP, así que Tuneup pregunta primero y no contacta nada de
M-Lab hasta que aceptás; la respuesta se puede cambiar en la misma pantalla. Una vez que aceptás, la prueba le pide a
`locate.measurementlab.net` un servidor cercano e intercambia datos de prueba con él, y envía el nombre de la app y,
como toda conexión, tu dirección IP. Sobre tus derechos sobre esos datos, mirá la
[política de privacidad de M-Lab](https://www.measurementlab.net/privacy/) y el contacto que indica; para preguntas
sobre la app, abrí un [issue en GitHub](https://github.com/icarloscornejo/TuneupForTV/issues).

La prueba de M-Lab usa una sola conexión por diseño. Contra un servidor lejano eso marca bastante menos de lo que tu
línea da con varias: en una computadora con una línea de 700 Mbps y un servidor a 80 ms marcó unos 280 Mbps, tanto con
el código de esta app como con un cliente NDT7 aparte.

La última opción es [fast.com](https://fast.com), la prueba de Netflix: elegila con **Servicio** o aceptá la oferta
cuando M-Lab falla. Tuneup solo muestra su página dentro de la app: el resultado es de fast.com, no lo mide la app. Al
abrirla se conecta con fast.com y con los servidores de Netflix que usa, y mueve datos de verdad. La página no puede
navegar fuera de fast.com, sus cookies se rechazan y su almacenamiento se borra, y **Atrás** regresa a la prueba de
velocidad. En un equipo sin WebView no aparece.
Tuneup configura la página con 8 conexiones paralelas y una prueba de al menos 15 segundos. El resultado igual depende
del navegador de tu TV (su WebView) y puede marcar menos que la misma página en una computadora.

Todo cambio pregunta primero, dice qué va a hacer y queda escrito en un diario, así que un cambio a medias se encuentra
y se muestra en el siguiente arranque.

<table>
  <tr>
    <td width="50%"><img src="screenshots/uninstall-confirm.png" alt="Confirmar una desinstalación"></td>
    <td width="50%"><img src="screenshots/uninstall-done.png" alt="Una desinstalación hecha"></td>
  </tr>
  <tr>
    <td width="50%"><img src="screenshots/force-stop-all.png" alt="Confirmar Forzar detención de todo"></td>
    <td width="50%"><img src="screenshots/force-stop-done.png" alt="Forzar detención de todo, hecho"></td>
  </tr>
</table>

## Limpieza, paso a paso

La lista hecha para este TV (elegida por marca y modelo), aplicada un paquete a la vez y totalmente reversible. La
primera vez te guía un asistente: elegir, confirmar, limpiar, resultado y, al final y opcional, un launcher más liviano.

<table>
  <tr>
    <td width="33%"><img src="screenshots/wizard-1-pick.png" alt="Elegir"><br><b>1. Elegir</b></td>
    <td width="33%"><img src="screenshots/wizard-2-confirm.png" alt="Confirmar"><br><b>2. Confirmar</b></td>
    <td width="33%"><img src="screenshots/wizard-3-run.png" alt="Limpiar"><br><b>3. Limpiar</b></td>
  </tr>
  <tr>
    <td width="33%"><img src="screenshots/wizard-4-result.png" alt="Resultado"><br><b>4. Resultado</b>, con Deshacer</td>
    <td width="33%"><img src="screenshots/wizard-5-launcher.png" alt="Launcher"><br><b>5. Launcher</b>, opcional</td>
    <td width="33%"><img src="screenshots/debloat-disabled.png" alt="Pestañas de la limpieza"><br><b>Después</b>, tres pestañas</td>
  </tr>
</table>

**Cuando un paquete falla**, la limpieza no se detiene. Un paquete que el TV rechaza se salta y la corrida sigue con el
resto; su fila muestra lo que dijo el TV, palabra por palabra, para que puedas sacarle una foto y reportarlo. Al final
podés deshacer solo los que fallaron, deshacer todo, o seguir con lo que quedó pendiente. La corrida solo se detiene
cuando un cambio deja algo para que decidás, y entonces pregunta: dejarlo así, o deshacerlo y seguir. Lo mismo funciona
con varios paquetes elegidos en la pantalla de Paquetes.

## Instalación

1. Bajá `TuneupForTV-X.Y.Z.apk` del [último release](https://github.com/icarloscornejo/TuneupForTV/releases/latest).
2. Mandalo del cel al TV con [LocalSend](https://localsend.org) (gratis y de código abierto; instalalo en los dos, con
   el mismo Wi-Fi).
3. Abrí el APK en el TV e instalalo. El TV puede pedirte que permitas instalar desde la app que recibió el archivo.

Las versiones siguientes llegan desde la propia app: **Ajustes > Buscar actualización** baja el release nuevo, lo
revisa contra el hash publicado con él y el TV te pide confirmar. Tuneup también busca una vez al abrirse y lo avisa en
la tarjeta de Ajustes cuando hay una versión nueva.

## Primer arranque

La app lee y cambia el TV a través de su propio ADB, así que la primera vez el TV te pide que confíes en ella: activá la
depuración por red en las opciones de desarrollador del TV, abrí Tuneup y, en el aviso, elegí **Permitir siempre** y
luego **Permitir**.

<table>
  <tr>
    <td width="50%"><img src="screenshots/notice.png" alt="Antes de empezar"></td>
    <td width="50%"><img src="screenshots/adb-permission.png" alt="Permitir la depuración USB"></td>
  </tr>
</table>

## Compilar

JDK 17+ y el SDK de Android.

```
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

## Listas de limpieza

La pantalla de limpieza trae 416 listas de [cleanyourtv](https://github.com/Gathin23/cleanyourtv) (MIT, licencia en
`app/src/main/assets/licenses/cleanyourtv.txt`), fijadas al commit `a1e948c665abf5af86c3aab08fe05053686a6bf3`, más
`mi-bravia-bf1.txt`, escrita y probada a mano para el BRAVIA BF1. El commit fijado y su fecha están en
`tools/cleanyourtv.pin`.

## Descarga del launcher

El launcher no viene dentro de la app. Cuando se abre el paso del launcher, Tuneup le pide a GitHub el último release de
[icarloscornejo/LightLauncher](https://github.com/icarloscornejo/LightLauncher) y busca dos archivos: el único `.apk`, y
un archivo `.sha256` con el mismo nombre más `.sha256` (por ejemplo `shasum -a 256 app-release.apk >
app-release.apk.sha256`). La etiqueta debe ser `vX.Y.Z`; la versión sale de ella.

El APK se descarga solo después de que confirmás, por https, y se instala solo si su SHA-256 es el publicado en ese
release. El hash viene del mismo release, así que quien controla ese release controla el APK: la confianza está en la
cuenta de GitHub que lo publica, y la firma no se fija.

Sin internet, sin repositorio, sin release, un archivo que falta o un hash que no coincide significan lo mismo: el
launcher no está disponible, no se instala nada, y el paso se puede saltar o intentar de nuevo. A un TV que ya tiene un
LightLauncher más nuevo que el publicado nunca se le baja de versión.

## Ideas a futuro

Hacia dónde podría ir Tuneup. Son ideas, no promesas.

- Un limpiador de archivos que nadie usa más (datos sobrantes de apps, cachés y descargas), con las mismas reglas que
  todo lo demás: muestra lo que va a quitar, pregunta primero y lleva un diario.
- Tuneup para un teléfono Android, para cuando preferís no instalarla en el TV: toda la app (paquetes, procesos,
  salud, limpieza y el launcher) manejada desde el teléfono como un control remoto, por el ADB del TV en la red, con la
  misma guarda y la misma forma de volver atrás.

## Licencia
Ver [LICENSE](LICENSE).
