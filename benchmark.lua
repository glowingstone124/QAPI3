local endpoints = {
  "/",
  "/app/latest",
  "/qo/time",
  "/qo/download/status",
  "/qo/alive/download",
  "/qo/metrics"
}

local ip_counter = 1
local req_counter = 0

request = function()
  req_counter = req_counter + 1
  local path = endpoints[(req_counter % #endpoints) + 1]
  ip_counter = (ip_counter % 250) + 1
  local ip = "10.0.1." .. ip_counter

  local headers = {}
  headers["X-Forwarded-For"] = ip
  headers["Accept"] = "application/json"

  return wrk.format("GET", path, headers)
end
