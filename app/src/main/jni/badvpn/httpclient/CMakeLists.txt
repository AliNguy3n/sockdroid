add_library(httpclient
    BHttpProxyClient.c
)

target_link_libraries(httpclient system flow flowextra)
