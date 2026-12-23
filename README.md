<div align="center">

<img src="docs/assets/icon-512.png" width="96" alt="">

# TV Launcher 1.4.7

**Launcher para Google TV, adaptado para uma TCL com antena digital.**

</div>

## Como navegar

- **Início** reúne o relógio, a data, o clima e os aplicativos em uma tela clara.
- **Seta para cima** abre Explorar. A busca aceita voz, títulos, intervalos de datas, nomes do elenco, direção, gêneros e notas. A disponibilidade de trailers, notas e ofertas depende dos serviços configurados.
- **Seta para baixo** abre a Central de controle. Em Entradas, escolha **TV ao vivo** para consultar os canais já sintonizados em uma TCL compatível.

## TV ao vivo

O guia usa a entrada de antena do Android e precisa da permissão de leitura `READ_TV_LISTINGS`. Sem a permissão ou sem uma entrada compatível, o atalho continua abrindo o aplicativo da TV. O launcher não inicia uma varredura. Os horários aparecem quando a TV fornece a programação.

| Controle | No guia |
| --- | --- |
| ↑ e ↓ | Percorrer a lista sem abrir o sinal |
| Números | Localizar um canal |
| OK | Assistir em tela cheia |
| → | Adicionar ou remover um favorito |
| ← | Alternar entre todos e favoritos |
| Segurar OK | Abrir pela TCL |

Durante a transmissão, ↑ ou CH+ avança e ↓ ou CH− retrocede. OK ou Voltar encerra a reprodução e retorna ao guia.

## Como compilar

Use JDK 17 e o Android SDK com plataforma e Build Tools 35. Na raiz do projeto, copie `config.example.properties` para `config.properties` apenas se ainda não tiver configuração. Preencha localmente as opções dos serviços desejados. Mantenha a configuração, o APK personalizado e a chave de assinatura fora do Git.

```sh
bash tools/test-mono.sh
python3 -B -m unittest discover -s tests -b
./build.sh
```

Para atualizar uma instalação existente preservando os dados, use a mesma chave de assinatura. O código Android fica em `app/`.

O código oficial está na branch [main](https://github.com/galvaodeoliveirab/tv-launcher/tree/main). A compilação gera `TVLauncher.apk`. Para atualizar sem apagar os dados, use `adb install -r TVLauncher.apk` com a TV conectada. O identificador Android continua sendo `io.freemytv` para preservar a instalação existente.

## Créditos

Baseado no **[Free My TV](https://github.com/simbasjungles/free-my-tv)**, de [simbasjungles](https://github.com/simbasjungles) e colaboradores, sob a licença MIT (veja [LICENSE](LICENSE)).
