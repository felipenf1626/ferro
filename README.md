# Ferro

App de acompanhamento de treino: grupos de exercícios, cronômetro de séries e
descanso, alertas por voz e histórico dos últimos 30 dias.

- **Site / app instalável (PWA):** https://felipenf1626.github.io/ferro/
- **APK Android (último):** https://github.com/felipenf1626/ferro/releases/latest/download/ferro.apk

## Como funciona

- `index.html` é o app inteiro (HTML, CSS e JavaScript). O site e o APK usam o mesmo arquivo.
- `sw.js` e `manifest.webmanifest` fazem o site funcionar offline e ser instalável.
  Ao mudar o `index.html`, aumente o número de `CACHE` em `sw.js`.
- `android/` é a casca Android: um WebView com o `index.html` e um serviço em
  primeiro plano que fala os avisos e mostra a contagem com a tela bloqueada.
- `.github/workflows/apk.yml` compila o APK no GitHub a cada atualização e
  publica em *Releases*.
