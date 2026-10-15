add_library(proxyclient
    ProxyClient.c
)

target_link_libraries(proxyclient socksclient httpclient system flow flowextra)
