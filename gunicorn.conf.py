# Lido automaticamente pelo gunicorn (mesmo com o comando antigo do painel do Render).
# Antes: 1 worker síncrono = 1 pedido por vez; o app manda vários juntos e o resto caía (502/503/429).
worker_class = "gthread"
workers = 1          # plano grátis: 512 MB; threads dividem a memória
threads = 8          # vários pedidos ao mesmo tempo (o trabalho é quase todo espera de rede)
timeout = 600        # downloads/junção de vídeo longos não são mortos no meio
graceful_timeout = 30
keepalive = 5
