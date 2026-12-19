tos.on("link_registry_read", function(sequence)
  local catalog, fault = tos.plugins.catalog{offset=0, limit=50}
  tos.state.set{linkRegistryRead=tos.json.encode{sequence=sequence, catalog=catalog,
    installed=tos.plugins.installed(), fault=fault}}
end)
