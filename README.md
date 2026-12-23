![TV Launcher: filmes, séries, esportes e seus apps em uma só tela](docs/capa.png)

# TV Launcher

Tela inicial para Google TV, adaptada para uma TCL com antena digital. Reúne seus aplicativos, sugestões do que assistir, esportes e TV aberta. Versão atual: **1.4.7**.

## Recursos

- **Início**: um filme em destaque, seus aplicativos favoritos, relógio e clima
- **Filmes e Séries**: sinopse, nota e o serviço onde cada título está
- **Locadora**: títulos para alugar ou comprar
- **Esportes**: próximos jogos, com horário e onde assistir
- **Minha Lista**: o que você guardou para ver depois
- **Busca**: por voz ou texto, com filtros de data, elenco, direção, gênero e nota
- **TV ao vivo**: guia dos canais da antena, com favoritos
- **Temas claro e escuro**

Trailers, notas e ofertas dependem dos serviços configurados.

![Telas de Filmes, Séries, Locadora e Esportes](docs/telas.png)

## Como navegar

| Controle | No Início |
| --- | --- |
| ← e → | Percorrer os aplicativos |
| ↓ | Abrir todos os aplicativos |
| ↑ | Ir para o menu do topo |
| OK | Abrir |

No menu do topo ficam as abas, a busca e, à direita, os botões de TV ao vivo, entradas HDMI, Bluetooth e ajustes.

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

Informações e imagens de filmes e séries: [TMDB](https://www.themoviedb.org). Este produto usa a API do TMDB, mas não é endossado nem certificado pelo TMDB. Marcas, logotipos e imagens pertencem aos respectivos donos.
